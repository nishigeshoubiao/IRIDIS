package com.iris.localai.videogen

/**
 * 3.7.120：libiris_video.so 的 JNI 桥，直接调用同包 libstable-diffusion.so（MobiInfer sdcpp-hexagon）的视频 C API。
 * 方法名与 app/src/main/cpp/videojni/video_jni.cpp 中的 Java_com_iris_localai_videogen_VideoNative_* 一一对应。
 */
internal object VideoNative {
    // 由 SdVideoEngine.ensureNative() 用绝对路径先加载 libstable-diffusion.so，再加载 libiris_video.so。
    interface Progress {
        fun onProgress(step: Int, steps: Int)
    }

    external fun nativeLastError(): String
    external fun nativeListDevices(): String

    external fun nativeCreate(
        diffusion: String, highNoise: String, t5: String, vae: String, taesd: String,
        backend: String, paramsBackend: String, threads: Int, flashAttn: Boolean, hexArch: String,
    ): Long

    external fun nativeGenerate(
        handle: Long, prompt: String, negative: String,
        width: Int, height: Int, frames: Int, fps: Int,
        steps: Int, cfg: Float, seed: Long,
        sigmas: FloatArray, sampler: String,
        initRgb: ByteArray?, initW: Int, initH: Int, initStrength: Float,
        outRaw: String, callback: Progress?,
    ): Boolean

    external fun nativeCancel(handle: Long)
    external fun nativeFree(handle: Long)
}
