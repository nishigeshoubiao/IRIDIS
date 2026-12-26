// IRIDIS 3.7.120: 极薄的 JNI 桥，直接调用同包内 libstable-diffusion.so（MobiInfer sdcpp-hexagon）的视频 C API。
// 只导出 VideoNative 的 native* 方法，不包含任何模型代码，所有推理都在 libstable-diffusion.so 里。
#include <jni.h>
#include <android/log.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#include "stable-diffusion.h"

extern "C" void sd_set_hexagon_arch(const char *arch);

#define TAG "IrisVideoJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

std::mutex g_err_mu;
std::string g_last_error;

void set_error(const std::string &e) {
    std::lock_guard<std::mutex> lk(g_err_mu);
    g_last_error = e;
}

// 当前 generate 调用的 Java 进度回调（同一时刻只跑一个视频任务）。
JNIEnv *g_cb_env = nullptr;
jobject g_cb_obj = nullptr;
jmethodID g_cb_mid = nullptr;
volatile bool g_cancelled = false;

void log_cb(enum sd_log_level_t level, const char *text, void *) {
    if (!text) return;
    const char *p = text;
    while (*p == '\n' || *p == '\r' || *p == ' ') p++;
    if (!*p) return;
    if (level == SD_LOG_ERROR || level == SD_LOG_WARN) {
        LOGW("sd: %s", p);
        // 只保留最近一条有意义的错误/警告，避免进度噪声覆盖关键报错
        std::lock_guard<std::mutex> lk(g_err_mu);
        size_t n = std::strlen(p);
        if (n > 600) n = 600;
        g_last_error.assign(p, n);
    } else {
        LOGI("sd: %s", p);
    }
}

void progress_cb(int step, int steps, float, void *) {
    if (g_cancelled || !g_cb_env || !g_cb_obj || !g_cb_mid) return;
    g_cb_env->CallVoidMethod(g_cb_obj, g_cb_mid, (jint) step, (jint) steps);
    if (g_cb_env->ExceptionCheck()) g_cb_env->ExceptionClear();
}

void init_callbacks() {
    static std::once_flag flag;
    std::call_once(flag, [] {
        sd_set_log_callback(log_cb, nullptr);
        sd_set_progress_callback(progress_cb, nullptr);
    });
}

struct JStr {
    JNIEnv *env;
    jstring js;
    const char *c;
    JStr(JNIEnv *e, jstring s) : env(e), js(s), c(s ? e->GetStringUTFChars(s, nullptr) : nullptr) {}
    ~JStr() { if (c) env->ReleaseStringUTFChars(js, c); }
    const char *get() const { return (c && c[0]) ? c : nullptr; }
};

struct VideoCtx {
    sd_ctx_t *ctx = nullptr;
};

// 本地头文件是 2026-11-04 版（ctx=336B），包内 libstable-diffusion.so 的 sd_ctx_params_init 在 336 处还写了
// 2 字节新字段。这里多分配 64 字节并清零，避免结构体尾部越界读取。
struct PaddedCtxParams {
    sd_ctx_params_t p;
    uint8_t pad[64];
};

inline void write_i32(FILE *f, int32_t v) {
    uint8_t b[4] = {(uint8_t) (v & 0xff), (uint8_t) ((v >> 8) & 0xff), (uint8_t) ((v >> 16) & 0xff), (uint8_t) ((v >> 24) & 0xff)};
    fwrite(b, 1, 4, f);
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_iris_localai_videogen_VideoNative_nativeLastError(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lk(g_err_mu);
    return env->NewStringUTF(g_last_error.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_iris_localai_videogen_VideoNative_nativeListDevices(JNIEnv *env, jobject) {
    init_callbacks();
    size_t need = sd_list_devices(nullptr, 0);
    if (need == 0) return env->NewStringUTF("");
    std::vector<char> buf(need + 2, 0);
    sd_list_devices(buf.data(), buf.size());
    return env->NewStringUTF(buf.data());
}

JNIEXPORT jlong JNICALL
Java_com_iris_localai_videogen_VideoNative_nativeCreate(
        JNIEnv *env, jobject,
        jstring diffusion, jstring highNoise, jstring t5, jstring vae, jstring taesd,
        jstring backend, jstring paramsBackend, jint threads, jboolean flashAttn, jstring hexArch) {
    init_callbacks();
    set_error("");

    // 保持 JNI 字符串生命周期覆盖整个 new_sd_ctx 调用。
    JStr d(env, diffusion), h(env, highNoise), t(env, t5), v(env, vae), ta(env, taesd);
    JStr be(env, backend), pbe(env, paramsBackend), arch(env, hexArch);

    PaddedCtxParams pp;
    std::memset(&pp, 0, sizeof(pp));
    sd_ctx_params_init(&pp.p);
    pp.p.diffusion_model_path = d.get();
    pp.p.high_noise_diffusion_model_path = h.get();
    pp.p.t5xxl_path = t.get();
    pp.p.vae_path = v.get();
    pp.p.taesd_path = ta.get();
    pp.p.backend = be.get();
    pp.p.params_backend = pbe.get();
    pp.p.n_threads = threads > 0 ? (int) threads : sd_get_num_physical_cores();
    pp.p.enable_mmap = true;
    pp.p.flash_attn = flashAttn;
    pp.p.diffusion_flash_attn = flashAttn;
    if (pp.p.backend && std::strstr(pp.p.backend, "HTP")) pp.p.vae_conv_direct = true;

    if (arch.get()) sd_set_hexagon_arch(arch.get());

    char *desc = sd_ctx_params_to_str(&pp.p);
    if (desc) {
        LOGI("new_sd_ctx params:\n%s", desc);
        std::free(desc);
    }

    sd_ctx_t *ctx = new_sd_ctx(&pp.p);
    if (!ctx) {
        std::lock_guard<std::mutex> lk(g_err_mu);
        if (g_last_error.empty()) g_last_error = "new_sd_ctx 失败（模型文件、内存或 NPU 后端加载失败）";
        LOGE("new_sd_ctx failed: %s", g_last_error.c_str());
        return 0;
    }
    if (!sd_ctx_supports_video_generation(ctx)) {
        set_error("当前加载的模型不支持视频生成（sd_ctx_supports_video_generation=false）");
        free_sd_ctx(ctx);
        return 0;
    }
    const char *ver = sd_get_model_version_name(ctx);
    LOGI("video ctx ready, model=%s", ver ? ver : "?");
    auto *vc = new VideoCtx();
    vc->ctx = ctx;
    return (jlong) (intptr_t) vc;
}

JNIEXPORT jboolean JNICALL
Java_com_iris_localai_videogen_VideoNative_nativeGenerate(
        JNIEnv *env, jobject,
        jlong handle, jstring prompt, jstring negative,
        jint width, jint height, jint frames, jint fps,
        jint steps, jfloat cfg, jlong seed,
        jfloatArray sigmas, jstring sampler,
        jbyteArray initRgb, jint initW, jint initH, jfloat initStrength,
        jstring outRaw, jobject callback) {
    auto *vc = (VideoCtx *) (intptr_t) handle;
    if (!vc || !vc->ctx) { set_error("视频上下文为空"); return JNI_FALSE; }
    set_error("");
    g_cancelled = false;

    JStr pr(env, prompt), ng(env, negative), sm(env, sampler), out(env, outRaw);
    if (!out.get()) { set_error("输出路径为空"); return JNI_FALSE; }

    std::vector<float> sig;
    if (sigmas) {
        jsize n = env->GetArrayLength(sigmas);
        if (n > 0) {
            sig.resize((size_t) n);
            env->GetFloatArrayRegion(sigmas, 0, n, sig.data());
        }
    }

    std::vector<uint8_t> initData;
    sd_image_t initImage = {0, 0, 3, nullptr};
    if (initRgb) {
        jsize n = env->GetArrayLength(initRgb);
        if (n > 0 && initW > 0 && initH > 0 && (size_t) n >= (size_t) initW * initH * 3) {
            initData.resize((size_t) n);
            env->GetByteArrayRegion(initRgb, 0, n, (jbyte *) initData.data());
            initImage.width = (uint32_t) initW;
            initImage.height = (uint32_t) initH;
            initImage.channel = 3;
            initImage.data = initData.data();
        }
    }

    sd_vid_gen_params_t vp;
    std::memset(&vp, 0, sizeof(vp));
    sd_vid_gen_params_init(&vp);
    vp.prompt = pr.get();
    vp.negative_prompt = ng.get();
    vp.width = width;
    vp.height = height;
    vp.video_frames = frames;
    vp.fps = fps;
    vp.seed = (int64_t) seed;

    int totalSteps = steps > 0 ? steps : 4;
    vp.sample_params.sample_steps = totalSteps;
    vp.sample_params.guidance.txt_cfg = cfg > 0 ? cfg : 1.0f;
    vp.sample_params.guidance.img_cfg = INFINITY;
    if (sm.get()) {
        enum sample_method_t m = str_to_sample_method(sm.get());
        if ((int) m >= 0 && m < SAMPLE_METHOD_COUNT) {
            vp.sample_params.sample_method = m;
        } else {
            LOGW("unknown sampler '%s', keep default", sm.get());
        }
    }
    if (!sig.empty()) {
        vp.sample_params.custom_sigmas = sig.data();
        vp.sample_params.custom_sigmas_count = (int) sig.size();
    }
    // 高噪阶段（Wan 2.2 A14B 双模型）：沿用相同采样器/CFG，步数 -1 表示按 sigmas 的 moe_boundary 自动切分。
    vp.high_noise_sample_params.sample_method = vp.sample_params.sample_method;
    vp.high_noise_sample_params.guidance.txt_cfg = vp.sample_params.guidance.txt_cfg;
    vp.high_noise_sample_params.guidance.img_cfg = INFINITY;
    vp.high_noise_sample_params.sample_steps = -1;

    if (initImage.data) {
        vp.init_image = initImage;
        vp.strength = initStrength > 0 ? initStrength : 1.0f;
    }

    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        g_cb_mid = env->GetMethodID(cls, "onProgress", "(II)V");
        env->DeleteLocalRef(cls);
        if (g_cb_mid) {
            g_cb_env = env;
            g_cb_obj = env->NewGlobalRef(callback);
        }
    }

    LOGI("generate_video start: %dx%d frames=%d fps=%d steps=%d cfg=%.2f seed=%lld sigmas=%zu sampler=%s init=%dx%d",
         width, height, frames, fps, totalSteps, cfg, (long long) seed, sig.size(),
         sm.get() ? sm.get() : "default", initW, initH);

    sd_video_generation_result_t *res = nullptr;
    bool ok = generate_video(vc->ctx, &vp, &res);

    if (g_cb_obj) {
        env->DeleteGlobalRef(g_cb_obj);
        g_cb_obj = nullptr;
    }
    g_cb_env = nullptr;
    g_cb_mid = nullptr;

    if (!ok || !res || !res->frames || res->frame_count <= 0) {
        std::lock_guard<std::mutex> lk(g_err_mu);
        if (g_last_error.empty()) g_last_error = g_cancelled ? "已取消" : "generate_video 失败（未返回任何帧）";
        LOGE("generate_video failed: %s", g_last_error.c_str());
        if (res) free_sd_video_generation_result(res);
        return JNI_FALSE;
    }

    int rw = (int) res->frames[0].width;
    int rh = (int) res->frames[0].height;
    int rfps = res->fps > 0 ? res->fps : fps;
    LOGI("generate_video done: frames=%d %dx%d fps=%d", res->frame_count, rw, rh, rfps);

    FILE *f = std::fopen(out.get(), "wb");
    if (!f) {
        set_error("无法写入临时视频帧文件");
        free_sd_video_generation_result(res);
        return JNI_FALSE;
    }
    write_i32(f, rw);
    write_i32(f, rh);
    write_i32(f, rfps);
    size_t px = (size_t) rw * (size_t) rh;
    std::vector<uint8_t> rgb(px * 3);
    for (int i = 0; i < res->frame_count; i++) {
        sd_image_t &im = res->frames[i];
        if ((int) im.width != rw || (int) im.height != rh || !im.data) continue;
        if (im.channel == 3) {
            std::fwrite(im.data, 1, px * 3, f);
        } else {
            const uint8_t *src = im.data;
            int ch = im.channel;
            for (size_t k = 0; k < px; k++) {
                if (ch == 1) {
                    rgb[k * 3] = rgb[k * 3 + 1] = rgb[k * 3 + 2] = src[k];
                } else {
                    rgb[k * 3] = src[k * ch];
                    rgb[k * 3 + 1] = src[k * ch + 1];
                    rgb[k * 3 + 2] = src[k * ch + 2];
                }
            }
            std::fwrite(rgb.data(), 1, px * 3, f);
        }
    }
    std::fclose(f);
    free_sd_video_generation_result(res);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_iris_localai_videogen_VideoNative_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto *vc = (VideoCtx *) (intptr_t) handle;
    g_cancelled = true;
    if (vc && vc->ctx) {
        LOGI("cancel requested");
        sd_cancel_generation(vc->ctx, SD_CANCEL_ALL);
    }
}

JNIEXPORT void JNICALL
Java_com_iris_localai_videogen_VideoNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *vc = (VideoCtx *) (intptr_t) handle;
    if (!vc) return;
    if (vc->ctx) free_sd_ctx(vc->ctx);
    delete vc;
}

}  // extern "C"
