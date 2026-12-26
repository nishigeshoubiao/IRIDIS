package com.mobiinfer.demo

import androidx.annotation.Keep

/**
 * JNI surface of MobiInfer's libimagegen.so (MOSS-Image on Qualcomm Hexagon HTP).
 *
 * The official library is built with the symbol names below and is loaded only by
 * [com.iris.localai.imagegen.MossNpuNative]; IRIDIS' own [LlamaEngine] shim lives next to it
 * and belongs to libmobiinfer.so.
 */
@Keep
class ImageEngine {
    external fun nativeSetenv(key: String, value: String)
    external fun nativeInit(
        diffusionModelPath: String, llmPath: String, vaePath: String,
        tokenizerPath: String, nThreads: Int, backend: String, hexagonArch: String,
    ): Boolean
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