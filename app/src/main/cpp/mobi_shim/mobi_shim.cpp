// Private-loader JNI shim for the prebuilt MobiInfer engine.
// The real libmobiinfer.so and its llama/ggml dependencies are opened with RTLD_LOCAL so their
// global symbols never interpose on IRIDIS's own libiris_llama.so / libiris_lhtp.so.
#include <jni.h>
#include <dlfcn.h>
#include <mutex>
#include <string>

static void *g_handle = nullptr;
static std::mutex g_mu;

static void *load_mobi(JNIEnv *env, const char *dir) {
    std::lock_guard<std::mutex> lk(g_mu);
    if (g_handle) return g_handle;
    if (!dir) {
        env->ThrowNew(env->FindClass("java/lang/RuntimeException"), "MobiInfer dir is null");
        return nullptr;
    }
    std::string path = std::string(dir) + "/libmobiinfer.so";
    g_handle = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!g_handle) {
        const char *e = dlerror();
        env->ThrowNew(env->FindClass("java/lang/RuntimeException"),
                      std::string("Cannot load MobiInfer runtime: ").append(e ? e : "unknown").c_str());
        return nullptr;
    }
    return g_handle;
}

static void *sym(JNIEnv *env, const char *name) {
    if (!g_handle) {
        env->ThrowNew(env->FindClass("java/lang/RuntimeException"), "MobiInfer runtime is not initialized");
        return nullptr;
    }
    void *p = dlsym(g_handle, name);
    if (!p) {
        env->ThrowNew(env->FindClass("java/lang/UnsatisfiedLinkError"),
                      std::string("MobiInfer runtime symbol missing: ").append(name).c_str());
    }
    return p;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_init(JNIEnv *env, jobject thiz, jstring nativeLibDir, jboolean allowHtp, jstring probePath) {
    const char *dir = nativeLibDir ? env->GetStringUTFChars(nativeLibDir, nullptr) : nullptr;
    void *h = load_mobi(env, dir);
    if (dir) env->ReleaseStringUTFChars(nativeLibDir, dir);
    if (!h) return;
    using Fn = void (*)(JNIEnv *, jobject, jstring, jboolean, jstring);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_init"));
    if (fn) fn(env, thiz, nativeLibDir, allowHtp, probePath);
}

// v0.5.13: top-level Kotlin external fun in LlamaEngine.kt -> JNI class LlamaEngineKt.
extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngineKt_nativeSetFilesDir(JNIEnv *env, jclass /*clazz*/, jstring dir) {
    using Fn = void (*)(JNIEnv *, jclass, jstring);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngineKt_nativeSetFilesDir"));
    if (fn) fn(env, nullptr, dir);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeSetCacheDir(JNIEnv *env, jobject thiz, jstring dir) {
    using Fn = void (*)(JNIEnv *, jobject, jstring);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeSetCacheDir"));
    if (fn) fn(env, thiz, dir);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeConfigureKvSnapshots(JNIEnv *env, jobject thiz, jstring snapshotDir, jboolean enabled, jlong maxBytes) {
    using Fn = void (*)(JNIEnv *, jobject, jstring, jboolean, jlong);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeConfigureKvSnapshots"));
    if (fn) fn(env, thiz, snapshotDir, enabled, maxBytes);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_load(JNIEnv *env, jobject thiz, jstring modelPath, jstring expertsPath, jint budgetMb, jint ctxSize) {
    using Fn = jint (*)(JNIEnv *, jobject, jstring, jstring, jint, jint);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_load"));
    return fn ? fn(env, thiz, modelPath, expertsPath, budgetMb, ctxSize) : 1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_setElasticResizeEnabledNative(JNIEnv *env, jobject thiz, jboolean enabled) {
    using Fn = void (*)(JNIEnv *, jobject, jboolean);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_setElasticResizeEnabledNative"));
    if (fn) fn(env, thiz, enabled);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_loadMmproj(JNIEnv *env, jobject thiz, jstring mmprojPath, jint imageMaxSliceNums) {
    using Fn = jint (*)(JNIEnv *, jobject, jstring, jint);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_loadMmproj"));
    return fn ? fn(env, thiz, mmprojPath, imageMaxSliceNums) : 1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_setMinicpmvVersionNative(JNIEnv *env, jobject thiz, jint version) {
    using Fn = void (*)(JNIEnv *, jobject, jint);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_setMinicpmvVersionNative"));
    if (fn) fn(env, thiz, version);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_setImageTokenLimitsNative(JNIEnv *env, jobject thiz, jint minT, jint maxT) {
    using Fn = void (*)(JNIEnv *, jobject, jint, jint);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_setImageTokenLimitsNative"));
    if (fn) fn(env, thiz, minT, maxT);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_setEnableThinkingNative(JNIEnv *env, jobject thiz, jboolean enable) {
    using Fn = void (*)(JNIEnv *, jobject, jboolean);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_setEnableThinkingNative"));
    if (fn) fn(env, thiz, enable);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_setSamplingTemperatureNative(JNIEnv *env, jobject thiz, jfloat temp) {
    using Fn = void (*)(JNIEnv *, jobject, jfloat);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_setSamplingTemperatureNative"));
    if (fn) fn(env, thiz, temp);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_setResidualProjectionNative(JNIEnv *env, jobject thiz, jstring path, jfloat scale) {
    using Fn = jint (*)(JNIEnv *, jobject, jstring, jfloat);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_setResidualProjectionNative"));
    return fn ? fn(env, thiz, path, scale) : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_prepare(JNIEnv *env, jobject thiz) {
    using Fn = jint (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_prepare"));
    return fn ? fn(env, thiz) : 1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_setToolSchemasNative(JNIEnv *env, jobject thiz, jstring json) {
    using Fn = void (*)(JNIEnv *, jobject, jstring);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_setToolSchemasNative"));
    if (fn) fn(env, thiz, json);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_restoreHistory(JNIEnv *env, jobject thiz, jobjectArray roles, jobjectArray texts, jintArray counts, jobjectArray images) {
    using Fn = jint (*)(JNIEnv *, jobject, jobjectArray, jobjectArray, jintArray, jobjectArray);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_restoreHistory"));
    return fn ? fn(env, thiz, roles, texts, counts, images) : 1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_processSystemPrompt(JNIEnv *env, jobject thiz, jstring prompt) {
    using Fn = jint (*)(JNIEnv *, jobject, jstring);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_processSystemPrompt"));
    return fn ? fn(env, thiz, prompt) : 1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_processUserPrompt(JNIEnv *env, jobject thiz, jstring prompt, jint nPredict) {
    using Fn = jint (*)(JNIEnv *, jobject, jstring, jint);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_processUserPrompt"));
    return fn ? fn(env, thiz, prompt, nPredict) : 1;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_mobiinfer_demo_LlamaEngine_generateNextToken(JNIEnv *env, jobject thiz) {
    using Fn = jstring (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_generateNextToken"));
    return fn ? fn(env, thiz) : nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_fullReset(JNIEnv *env, jobject thiz) {
    using Fn = void (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_fullReset"));
    if (fn) fn(env, thiz);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeCancelGeneration(JNIEnv *env, jobject thiz) {
    using Fn = void (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeCancelGeneration"));
    if (fn) fn(env, thiz);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_unload(JNIEnv *env, jobject thiz) {
    using Fn = void (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_unload"));
    if (fn) fn(env, thiz);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_shutdown(JNIEnv *env, jobject thiz) {
    using Fn = void (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_shutdown"));
    if (fn) fn(env, thiz);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeGetActiveBackend(JNIEnv *env, jobject thiz) {
    using Fn = jstring (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeGetActiveBackend"));
    return fn ? fn(env, thiz) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeGetBackendDescription(JNIEnv *env, jobject thiz) {
    using Fn = jstring (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeGetBackendDescription"));
    return fn ? fn(env, thiz) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_mobiinfer_demo_LlamaEngine_lastErrorNative(JNIEnv *env, jobject thiz) {
    using Fn = jstring (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_lastErrorNative"));
    return fn ? fn(env, thiz) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeMoeStats(JNIEnv *env, jobject thiz) {
    using Fn = jstring (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeMoeStats"));
    return fn ? fn(env, thiz) : nullptr;
}
extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_resetPerformanceStatsNative(JNIEnv *env, jobject thiz) {
    using Fn = void (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_resetPerformanceStatsNative"));
    if (fn) fn(env, thiz);
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_mobiinfer_demo_LlamaEngine_readPerformanceStatsNative(JNIEnv *env, jobject thiz) {
    using Fn = jdoubleArray (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_readPerformanceStatsNative"));
    return fn ? fn(env, thiz) : nullptr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mobiinfer_demo_LlamaEngine_wasContextTruncatedNative(JNIEnv *env, jobject thiz) {
    using Fn = jboolean (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_wasContextTruncatedNative"));
    return fn ? fn(env, thiz) : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeIsLowVmem(JNIEnv *env, jobject thiz) {
    using Fn = jboolean (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeIsLowVmem"));
    return fn ? fn(env, thiz) : JNI_FALSE;
}

// ---- Official server-first path (loopback /v1/chat/completions) ----
extern "C" JNIEXPORT jstring JNICALL
Java_com_mobiinfer_demo_LlamaEngine_localApiInternalTokenNative(JNIEnv *env, jobject thiz) {
    using Fn = jstring (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_localApiInternalTokenNative"));
    return fn ? fn(env, thiz) : nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_rebindLocalApiNative(JNIEnv *env, jobject thiz, jstring host, jint port, jstring key) {
    using Fn = jint (*)(JNIEnv *, jobject, jstring, jint, jstring);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_rebindLocalApiNative"));
    return fn ? fn(env, thiz, host, port, key) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_localApiPortNative(JNIEnv *env, jobject thiz) {
    using Fn = jint (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_localApiPortNative"));
    return fn ? fn(env, thiz) : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mobiinfer_demo_LlamaEngine_stopLocalApiNative(JNIEnv *env, jobject thiz) {
    using Fn = void (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_stopLocalApiNative"));
    if (fn) fn(env, thiz);
}

// ---- v0.5.13 additions ----
extern "C" JNIEXPORT jstring JNICALL
Java_com_mobiinfer_demo_LlamaEngine_nativeReadLastRequestDiagnostics(JNIEnv *env, jobject thiz) {
    using Fn = jstring (*)(JNIEnv *, jobject);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_nativeReadLastRequestDiagnostics"));
    return fn ? fn(env, thiz) : nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mobiinfer_demo_LlamaEngine_prefillImageRgb(JNIEnv *env, jobject thiz, jbyteArray rgb, jint width, jint height) {
    using Fn = jint (*)(JNIEnv *, jobject, jbyteArray, jint, jint);
    auto fn = reinterpret_cast<Fn>(sym(env, "Java_com_mobiinfer_demo_LlamaEngine_prefillImageRgb"));
    return fn ? fn(env, thiz, rgb, width, height) : 0;
}
