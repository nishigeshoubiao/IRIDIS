package com.mobiinfer.demo

/** 3.7.171: v0.5.14 新加，官方在 nativeSetCacheDir 前注册 Context.filesDir（内存压力恢复用）。 */
internal external fun nativeSetFilesDir(filesDir: String)

/**
 * Minimal JNI surface for the prebuilt MobiInfer engine (v0.5.14) bundled in IRIDIS.
 *
 * The native methods are implemented by libmobishim.so, which dlopens libmobiinfer.so with
 * RTLD_LOCAL so MobiInfer's llama/ggml symbols stay isolated from IRIDIS's own libiris_llama /
 * libiris_lhtp libraries. Class and method names must stay exactly as in MobiInfer: its JNI
 * functions are registered by name and call back into onPrefillProgressFromNative.
 */
class LlamaEngine {
    @Volatile
    var onPrefillProgress: ((processed: Int, total: Int, cache: Int, timeMs: Long) -> Unit)? = null

    /** Called by native prefill progress reporting. */
    fun onPrefillProgressFromNative(processed: Int, total: Int, cache: Int, timeMs: Long) {
        runCatching { onPrefillProgress?.invoke(processed, total, cache, timeMs) }
    }

    external fun init(nativeLibDir: String, allowHtp: Boolean, probePath: String?)
    external fun nativeSetCacheDir(cacheDir: String)
    external fun nativeConfigureKvSnapshots(snapshotDir: String, enabled: Boolean, maxBytes: Long)
    external fun load(modelPath: String, expertsPath: String?, memoryBudgetMb: Int, contextSize: Int): Int
    external fun setElasticResizeEnabledNative(enabled: Boolean)
    external fun setImageTokenLimitsNative(minTokens: Int, maxTokens: Int)
    external fun loadMmproj(mmprojPath: String, imageMaxSliceNums: Int): Int
    external fun setMinicpmvVersionNative(version: Int)
    external fun setEnableThinkingNative(enable: Boolean)
    external fun setSamplingTemperatureNative(temp: Float)
    /** 0.5.16.1 无限制模式：加载前/运行时设置 residual projection 适配器；0 = 成功，-1 = 参数错误。 */
    external fun setResidualProjectionNative(path: String, scale: Float): Int
    external fun prepare(): Int
    external fun setToolSchemasNative(toolSchemasJson: String?)
    external fun restoreHistory(
        roles: Array<String>,
        texts: Array<String>,
        imageCounts: IntArray,
        images: Array<ByteArray>,
    ): Int
    external fun processSystemPrompt(systemPrompt: String): Int
    external fun processUserPrompt(userPrompt: String, predictLength: Int): Int
    external fun generateNextToken(): String?
    external fun fullReset()
    external fun nativeCancelGeneration()
    external fun unload()
    external fun shutdown()
    external fun nativeGetActiveBackend(): String?
    external fun nativeGetBackendDescription(): String?
    external fun lastErrorNative(): String?
    external fun nativeMoeStats(): String?
    /** v0.5.14 新增：最近一次请求诊断信息（供日志/排障用）。 */
    external fun nativeReadLastRequestDiagnostics(): String?
    /** v0.5.14 新增：直接 RGB 视觉预填充入口（官方直连路径使用；IRIDIS 本地 HTTP 多模态路径暂不调用）。 */
    external fun prefillImageRgb(rgbData: ByteArray, width: Int, height: Int): Int
    external fun resetPerformanceStatsNative()
    external fun readPerformanceStatsNative(): DoubleArray
    external fun wasContextTruncatedNative(): Boolean
    external fun nativeIsLowVmem(): Boolean
    external fun localApiInternalTokenNative(): String?
    external fun rebindLocalApiNative(host: String, port: Int, key: String): Int
    external fun localApiPortNative(): Int
    external fun stopLocalApiNative()

    companion object {
        const val TAG = "IrisMobiInfer"
    }
}