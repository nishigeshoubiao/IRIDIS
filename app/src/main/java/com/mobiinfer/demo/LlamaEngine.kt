package com.mobiinfer.demo

/**
 * Minimal JNI surface for the prebuilt MobiInfer engine (v0.5.10) bundled in IRIDIS.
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