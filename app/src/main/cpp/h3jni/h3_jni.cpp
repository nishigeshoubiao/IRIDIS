// 3.7.122: MiniMax H3（带声音）JNI 桥。
// 直接 dlopen Nightmare 的 libdit_engine.so（ABI 111），按 Nightmare PipelineDit 的参数
// 调 dit_engine_api.generate_video：dit.gguf + llm.gguf(Qwen3-VL-4B) + vae.gguf +
// audio_vae.safetensors + clipproj.safetensors（经 NM_H3_CLIPPROJ 传入）。
// 视频帧写成 IRIDIS Mp4Writer 的 12 字节头 raw（width,height,fps + RGB8 帧），
// 音频写成 NMA1（"NMA1" + int32 rate/channels + int64 frames + float32 交错 PCM）。
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "DitEngine.h"

#define TAG "IrisH3"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

std::mutex g_err_mu;
std::string g_last_error;
std::string g_log_tail;
JavaVM* g_vm = nullptr;
void* g_dl = nullptr;
const dit_engine_api* g_api = nullptr;
std::atomic<bool> g_cancel{false};
std::mutex g_ctx_mu;

void set_error(const std::string& msg) {
    std::lock_guard<std::mutex> lk(g_err_mu);
    g_last_error = msg;
    LOGE("%s", msg.c_str());
}

void append_log(const char* text) {
    if (!text) return;
    std::lock_guard<std::mutex> lk(g_err_mu);
    if (g_log_tail.size() > 3000) g_log_tail.erase(0, g_log_tail.size() - 1500);
    g_log_tail += text;
    g_log_tail += '\n';
}

void log_cb(int level, const char* text, void*) {
    if (!text) return;
    append_log(text);
    __android_log_print(level <= 1 ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO, TAG, "%s", text);
}

struct H3Ctx {
    dit_ctx* ctx = nullptr;
    const dit_engine_api* api = nullptr;
};

struct RunData {
    FILE* raw = nullptr;
    int width = 0;
    int height = 0;
    int fps = 24;
    int frame_count = 0;
    int expected_frames = 0;
    std::vector<float> audio;
    int audio_channels = 0;
    int audio_rate = 0;
    JNIEnv* env = nullptr;
    jobject cb = nullptr;
    jmethodID on_progress = nullptr;
    bool cb_failed = false;
    std::string error;
};

void put_i32(uint8_t* p, int32_t v) {
    p[0] = (uint8_t) (v & 0xFF);
    p[1] = (uint8_t) ((v >> 8) & 0xFF);
    p[2] = (uint8_t) ((v >> 16) & 0xFF);
    p[3] = (uint8_t) ((v >> 24) & 0xFF);
}

bool progress_cb(int step, int total_steps, float, void* ud) {
    auto* rd = static_cast<RunData*>(ud);
    if (!rd) return !g_cancel.load();
    if (rd->cb && rd->on_progress && rd->env) {
        rd->env->CallVoidMethod(rd->cb, rd->on_progress, step, total_steps);
        if (rd->env->ExceptionCheck()) {
            rd->env->ExceptionClear();
            rd->cb_failed = true;
        }
    }
    return !g_cancel.load() && !rd->cb_failed;
}

void audio_cb(const float* samples, uint64_t sample_count, int channels, int sample_rate, void* ud) {
    auto* rd = static_cast<RunData*>(ud);
    if (!rd || !samples || channels <= 0 || sample_count == 0) return;
    // sample_count 为每通道帧数（与 Nightmare PipelineDit::forwardVideoAudio 一致）。
    size_t n = static_cast<size_t>(sample_count) * static_cast<size_t>(channels);
    rd->audio.assign(samples, samples + n);
    rd->audio_channels = channels;
    rd->audio_rate = sample_rate;
    LOGI("H3 audio: %llu frames, %d ch, %d Hz", (unsigned long long) sample_count, channels, sample_rate);
}

bool frame_cb(int index, int count, const uint8_t* rgb, int w, int h, void* ud) {
    auto* rd = static_cast<RunData*>(ud);
    if (!rd || !rd->raw || !rgb) return false;
    if (rd->frame_count == 0) {
        // 以实际解码出的首帧画幅为准（应与请求一致）。
        if (w > 0 && h > 0) {
            rd->width = w;
            rd->height = h;
        }
        uint8_t hdr[12];
        put_i32(hdr, rd->width);
        put_i32(hdr + 4, rd->height);
        put_i32(hdr + 8, rd->fps);
        fwrite(hdr, 1, 12, rd->raw);
    }
    size_t px = static_cast<size_t>(w) * static_cast<size_t>(h) * 3;
    if (fwrite(rgb, 1, px, rd->raw) != px) {
        rd->error = "写入视频帧失败（存储空间不足？）";
        return false;
    }
    rd->frame_count++;
    return !g_cancel.load();
}

bool ensure_engine_loaded(const char* engine_path, std::string& err) {
    std::lock_guard<std::mutex> lk(g_ctx_mu);
    if (g_api) return true;
    if (!engine_path || !*engine_path) {
        err = "缺少 libdit_engine.so 路径";
        return false;
    }
    g_dl = dlopen(engine_path, RTLD_NOW | RTLD_LOCAL);
    if (!g_dl) {
        const char* e = dlerror();
        err = std::string("加载 libdit_engine.so 失败: ") + (e ? e : "unknown");
        return false;
    }
    auto fn = reinterpret_cast<dit_engine_get_api_fn>(dlsym(g_dl, DIT_ENGINE_ENTRY_SYMBOL));
    if (!fn) {
        err = "libdit_engine.so 缺少 dit_engine_get_api";
        dlclose(g_dl);
        g_dl = nullptr;
        return false;
    }
    const dit_engine_api* api = fn(DIT_ENGINE_ABI_VERSION);
    if (!api) {
        err = "libdit_engine.so ABI 不匹配（需要 111）";
        dlclose(g_dl);
        g_dl = nullptr;
        return false;
    }
    g_api = api;
    if (api->set_log_callback) api->set_log_callback(log_cb, nullptr);
    LOGI("libdit_engine.so loaded, abi=%d", DIT_ENGINE_ABI_VERSION);
    return true;
}

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* p = env->GetStringUTFChars(s, nullptr);
    std::string out = p ? p : "";
    if (p) env->ReleaseStringUTFChars(s, p);
    return out;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_iris_localai_videogen_H3Native_nativeLastError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lk(g_err_mu);
    std::string msg = g_last_error;
    if (msg.empty() && !g_log_tail.empty()) msg = g_log_tail;
    return env->NewStringUTF(msg.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_iris_localai_videogen_H3Native_nativeCreate(
        JNIEnv* env, jobject, jstring enginePath, jstring runtimeDir, jstring diffusionPath,
        jstring llmPath, jstring vaePath, jstring audioVaePath, jstring clipProjPath,
        jstring backend, jint threads) {
    std::string engine = jstr(env, enginePath);
    std::string runtime = jstr(env, runtimeDir);
    std::string diffusion = jstr(env, diffusionPath);
    std::string llm = jstr(env, llmPath);
    std::string vae = jstr(env, vaePath);
    std::string audio_vae = jstr(env, audioVaePath);
    std::string clipproj = jstr(env, clipProjPath);
    std::string back = jstr(env, backend);

    // 每次创建前清空旧错误/日志，失败时给 Kotlin 返回空指针 + lastError。
    {
        std::lock_guard<std::mutex> lk(g_err_mu);
        g_last_error.clear();
        g_log_tail.clear();
    }
    std::string err;
    if (!ensure_engine_loaded(engine.c_str(), err)) {
        set_error(err);
        return 0;
    }
    // Nightmare 的 H3 launch 环境：ClipProj 路径必须在 create 前设置；DSP 骨骼搜索路径
    // 需要包含解包后的 ditlibs 与平台默认目录。
    setenv("NM_H3_CLIPPROJ", clipproj.c_str(), 1);
    std::string dsp = runtime + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/dsp";
    setenv("ADSP_LIBRARY_PATH", dsp.c_str(), 1);
    setenv("DSP_LIBRARY_PATH", dsp.c_str(), 1);

    dit_ctx_params p{};
    p.kind = DIT_MODEL_WAN;
    p.diffusion_model_path = diffusion.c_str();
    p.llm_path = llm.c_str();
    p.llm_vision_path = nullptr;
    p.vae_path = vae.c_str();
    p.backend = back.c_str();
    p.params_backend = nullptr;
    p.n_threads = threads > 0 ? threads : 4;
    p.flash_attn = false;             // Nightmare H3: 只开扩散 flash attention，文本编码器不开
    p.vae_conv_direct = true;
    p.lora_apply_mode = 0;
    p.t5xxl_path = nullptr;
    p.taesd_path = nullptr;
    p.enable_mmap = true;             // te=CPU 用 mmap，权重页可回收
    p.diffusion_flash_attn = true;
    p.audio_vae_path = audio_vae.c_str();

    LOGI("H3 create: backend=%s threads=%d", back.c_str(), p.n_threads);
    dit_ctx* ctx = g_api->create(&p);
    if (!ctx) {
        const char* e = g_api->last_error ? g_api->last_error(nullptr) : nullptr;
        set_error(e && *e ? std::string(e) : "H3 引擎初始化失败（详情见 logcat IrisH3）");
        return 0;
    }
    auto* h = new H3Ctx();
    h->ctx = ctx;
    h->api = g_api;
    return reinterpret_cast<jlong>(h);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_iris_localai_videogen_H3Native_nativeGenerate(
        JNIEnv* env, jobject, jlong handle, jstring prompt, jstring negative,
        jint width, jint height, jint frames, jint fps, jint steps, jfloat cfg,
        jlong seed, jbyteArray initRgb, jint initW, jint initH,
        jstring outRaw, jstring outPcm, jobject callback) {
    auto* h = reinterpret_cast<H3Ctx*>(handle);
    if (!h || !h->ctx || !h->api) {
        set_error("H3 引擎句柄无效");
        return JNI_FALSE;
    }
    std::string prompt_s = jstr(env, prompt);
    std::string neg_s = jstr(env, negative);
    std::string raw_path = jstr(env, outRaw);
    std::string pcm_path = jstr(env, outPcm);
    std::vector<uint8_t> init;
    if (initRgb != nullptr) {
        jsize len = env->GetArrayLength(initRgb);
        if (len > 0) {
            init.resize(static_cast<size_t>(len));
            env->GetByteArrayRegion(initRgb, 0, len, reinterpret_cast<jbyte*>(init.data()));
        }
    }

    g_cancel.store(false);
    RunData rd;
    rd.width = width;
    rd.height = height;
    rd.fps = fps > 0 ? fps : 24;
    rd.expected_frames = frames;
    rd.env = env;
    rd.cb = callback;
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        rd.on_progress = env->GetMethodID(cls, "onProgress", "(II)V");
        env->DeleteLocalRef(cls);
    }
    rd.raw = fopen(raw_path.c_str(), "wb");
    if (!rd.raw) {
        set_error("无法写入临时视频文件: " + raw_path);
        return JNI_FALSE;
    }

    dit_video_params p{};
    p.prompt = prompt_s.c_str();
    p.negative_prompt = neg_s.c_str();
    p.width = width;
    p.height = height;
    p.frames = frames;
    p.fps = rd.fps;
    p.steps = steps;
    p.cfg_scale = cfg;
    p.flow_shift = 0.0f;           // FastH3 用模型默认（12），与 Nightmare H3Node 一致
    p.seed = static_cast<int64_t>(seed);
    p.sample_method = "euler";
    p.sigmas = nullptr;
    p.sigma_count = 0;
    if (!init.empty() && initW > 0 && initH > 0 &&
        init.size() == static_cast<size_t>(initW) * initH * 3) {
        p.start_image_rgb = init.data();
        p.start_width = initW;
        p.start_height = initH;
    }
    p.temporal_tiling = false;     // H3Node: temporal_tiling=false, tiling_args=""
    p.tiling_args = "";
    p.vae_tile_size = 0;
    p.vae_tile_overlap = 0.0f;
    p.lora_paths = nullptr;
    p.lora_multipliers = nullptr;
    p.lora_count = 0;
    p.on_audio = &audio_cb;

    LOGI("H3 generate: %dx%d frames=%d fps=%d steps=%d cfg=%.2f seed=%lld init=%s",
         width, height, frames, rd.fps, steps, cfg, (long long) seed,
         p.start_image_rgb ? "yes" : "no");
    const bool ok = h->api->generate_video(h->ctx, &p, progress_cb, nullptr, frame_cb, &rd);
    fflush(rd.raw);
    fclose(rd.raw);
    rd.raw = nullptr;

    if (!ok || rd.frame_count <= 0) {
        std::string msg = rd.error;
        if (msg.empty()) {
            const char* e = h->api->last_error ? h->api->last_error(h->ctx) : nullptr;
            msg = e && *e ? std::string(e) : (g_cancel.load() ? "已取消" : "H3 生成失败");
        }
        set_error(msg);
        remove(raw_path.c_str());
        return JNI_FALSE;
    }

    if (!rd.audio.empty() && rd.audio_channels > 0 && rd.audio_rate > 0) {
        FILE* af = fopen(pcm_path.c_str(), "wb");
        if (!af) {
            set_error("无法写入音频临时文件: " + pcm_path);
            remove(raw_path.c_str());
            return JNI_FALSE;
        }
        fwrite("NMA1", 1, 4, af);
        int32_t hdr[2] = {(int32_t) rd.audio_rate, (int32_t) rd.audio_channels};
        fwrite(hdr, sizeof(int32_t), 2, af);
        int64_t sample_frames = (int64_t) (rd.audio.size() / (size_t) rd.audio_channels);
        fwrite(&sample_frames, sizeof(int64_t), 1, af);
        fwrite(rd.audio.data(), sizeof(float), rd.audio.size(), af);
        fclose(af);
        LOGI("H3 audio saved: %lld frames, %d Hz, %d ch", (long long) sample_frames,
             rd.audio_rate, rd.audio_channels);
    } else {
        remove(pcm_path.c_str());
    }
    LOGI("H3 generate done: %d frames (%dx%d @%d), audio=%zu samples",
         rd.frame_count, rd.width, rd.height, rd.fps, rd.audio.size());
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_iris_localai_videogen_H3Native_nativeCancel(JNIEnv*, jobject, jlong) {
    g_cancel.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_iris_localai_videogen_H3Native_nativeFree(JNIEnv*, jobject, jlong handle) {
    auto* h = reinterpret_cast<H3Ctx*>(handle);
    if (!h) return;
    if (h->ctx && h->api && h->api->destroy) h->api->destroy(h->ctx);
    delete h;
}