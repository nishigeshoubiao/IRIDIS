package com.mobiinfer.demo

import androidx.annotation.Keep

/**
 * JNI surface of MobiInfer's libimagegen.so (v0.5.16.1).
 *
 * The library is built with the symbol names below and is loaded only by
 * [com.iris.localai.imagegen.MossNpuNative] / [com.iris.localai.videogen.H3PiVideoEngine].
 * IRIDIS also ships `nativeGenerateImg2Img` and `nativeSetenv` compatibility helpers in the
 * custom libimagegen build (source kept under app/src/main/cpp/imagegen-wrap).
 */
@Keep
class ImageEngine {
    external fun nativeCheckCpuSupport(): String?
    external fun nativeConfigureRuntime(filesDir: String, adspLibDir: String)
    external fun nativeSetenv(key: String, value: String)
    external fun nativeInit(
        diffusionModelPath: String, llmPath: String, vaePath: String,
        tokenizerPath: String, nThreads: Int, backend: String,
        hexagonArch: Int, hexagonStatus: Int, ramTier: Int, vmemTier: Int, policyFlags: Int,
    ): Boolean
    external fun nativeInitEx(
        diffusionModelPath: String, llmPath: String, vaePath: String,
        tokenizerPath: String, connectorsPath: String,
        moeManifestPath: String, moeMode: Int, moeBackend: String, moeBudgetMb: Long,
        nThreads: Int, backend: String,
        hexagonArch: Int, hexagonStatus: Int, ramTier: Int, vmemTier: Int, policyFlags: Int,
    ): Boolean
    external fun nativeMoeReportedBytes(): Long
    external fun nativeInitVideo(
        diffusionModelPath: String, llmPath: String, vaePath: String, connectorsPath: String,
        llmVisionPath: String, audioVaePath: String, weightsOverridePath: String,
        maxVram: String, disablePrefetch: Boolean, paramsBackend: String,
        nThreads: Int, backend: String, hexagonArch: String,
    ): Boolean
    external fun nativeGenerateVideo(
        prompt: String, width: Int, height: Int, frames: Int, fps: Int, steps: Int,
        cfg: Float, seed: Long, sigmas: FloatArray?, vaeTileSize: Int, vaeTileHeight: Int,
        temporalTiling: Boolean,
    ): Array<Any>?
    external fun nativeGenerate(
        prompt: String, negative: String,
        width: Int, height: Int, steps: Int, cfg: Float,
        seed: Long, outPngPath: String,
    ): Long
    /** 3.7.110: img2img on the Hexagon NPU (initRgb = row-major RGB8, initW*initH*3). */
    external fun nativeGenerateImg2Img(
        prompt: String, negative: String,
        width: Int, height: Int, steps: Int, cfg: Float,
        seed: Long, outPngPath: String,
        initRgb: ByteArray, initWidth: Int, initHeight: Int, strength: Float,
    ): Long
    external fun nativeLastError(): String
    external fun nativeSetProgressListener(listener: Any?)
    external fun nativeModelVersion(): String
    external fun nativeFree()
}
