package com.iris.localai.videogen

/**
 * 3.7.122: MiniMax H3 原生桥（libiris_h3.so → dlopen Nightmare libdit_engine.so ABI 111）。
 * 只在 :imagegen 进程里加载；视频帧写成 Mp4Writer 的 raw 格式，音频写成 NMA1。
 */
internal object H3Native {
    interface Progress {
        fun onProgress(step: Int, steps: Int)
    }

    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null

    @Synchronized
    fun ensureLoaded(context: android.content.Context): String? {
        if (loaded) return loadError
        val dir = java.io.File(context.applicationInfo.nativeLibraryDir)
        if (!java.io.File(dir, "libiris_h3.so").isFile || !java.io.File(dir, "libdit_engine.so").isFile) {
            loadError = "缺少 H3 原生库 libiris_h3.so / libdit_engine.so（安装包不完整？）"
            return loadError
        }
        return try {
            // libdit_engine.so 由 nativeCreate 用绝对路径 dlopen，这里只加载薄 JNI 桥。
            System.load(java.io.File(dir, "libiris_h3.so").absolutePath)
            loaded = true
            loadError = null
            null
        } catch (t: Throwable) {
            loaded = false
            loadError = t.message ?: t.javaClass.simpleName
            loadError
        }
    }

    external fun nativeCreate(
        enginePath: String,
        runtimeDir: String,
        diffusionPath: String,
        llmPath: String,
        vaePath: String,
        audioVaePath: String,
        clipProjPath: String,
        backend: String,
        threads: Int,
    ): Long

    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        negative: String,
        width: Int,
        height: Int,
        frames: Int,
        fps: Int,
        steps: Int,
        cfg: Float,
        seed: Long,
        initRgb: ByteArray?,
        initW: Int,
        initH: Int,
        outRaw: String,
        outPcm: String,
        callback: Progress?,
    ): Boolean

    external fun nativeCancel(handle: Long)

    external fun nativeFree(handle: Long)

    external fun nativeLastError(): String
}