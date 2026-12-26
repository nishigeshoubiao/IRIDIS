package com.iris.localai.videogen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.Os
import android.util.Log
import com.iris.localai.imagegen.DeviceProbe
import com.iris.localai.imagegen.ImageModel
import com.llmhub.llmhub.videogen.Mp4Writer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 3.7.120：在 `:imagegen` 进程里用包内 libstable-diffusion.so（MobiInfer sdcpp-hexagon）直接跑 Wan 2.2 视频。
 * Wan 2.2 Turbo 5B：diffusion(HTP 或 CPU) + UMT5(CPU) + TAEHV(taew2_2)；Wan 2.2 14B I2V：高/低噪双模型 + taew2_1 + 首帧图。
 * 模型路径与 VideoCatalog 的下载目录一致；MiniMax H3 走 H3VideoEngine（Nightmare libdit_engine.so），Neodragon 仍仅下载。
 */
internal object SdVideoEngine {
    private const val TAG = "IrisSdVideo"
    private val TURBO_SIGMAS = floatArrayOf(1.0f, 0.9375f, 0.8333f, 0.625f, 0.0f)

    @Volatile private var nativeReady = false
    @Volatile private var loadError: String? = null
    @Volatile private var hexArch = ""
    @Volatile private var handle = 0L
    @Volatile private var cancelled = false

    data class ModelFiles(
        val diffusion: String,
        val highNoise: String?,
        val t5: String,
        val taesd: String,
        val vae: String?,
    )

    fun modelFiles(context: Context, model: ImageModel): ModelFiles? {
        val root = VideoStorage.rootForModel(context, model) ?: return null
        fun path(suffix: String): String? =
            model.files.firstOrNull { it.path.endsWith(suffix) }?.let { rf ->
                File(root, rf.path).takeIf { it.isFile && it.length() > 0 }?.absolutePath
            }
        return when (model.id) {
            VideoCatalog.WAN22_TURBO_5B.id -> ModelFiles(
                diffusion = path("/dit.gguf") ?: return null,
                highNoise = null,
                t5 = path("/umt5.gguf") ?: return null,
                taesd = path("taew2_2.safetensors") ?: return null,
                vae = null,
            )
            VideoCatalog.WAN22_14B_I2V.id -> ModelFiles(
                diffusion = path("/wan22-14b-i2v/dit.gguf") ?: path("/dit.gguf") ?: return null,
                highNoise = path("/wan22-14b-i2v/dit_high.gguf") ?: path("/dit_high.gguf") ?: return null,
                t5 = path("/umt5.gguf") ?: return null,
                taesd = path("taew2_1.safetensors") ?: return null,
                vae = null,
            )
            else -> null
        }
    }

    @Synchronized
    private fun ensureNative(context: Context): String? {
        if (nativeReady) return loadError
        val dir = File(context.applicationInfo.nativeLibraryDir)
        if (!File(dir, "libstable-diffusion.so").isFile || !File(dir, "libiris_video.so").isFile) {
            loadError = "缺少原生视频库 libiris_video.so / libstable-diffusion.so（安装包不完整？）"
            return loadError
        }
        return try {
            val adsp = "${dir.absolutePath};/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp"
            runCatching {
                Os.setenv("KMP_BLOCKTIME", "0", true)
                Os.setenv("OMP_WAIT_POLICY", "PASSIVE", true)
                Os.setenv("ADSP_LIBRARY_PATH", adsp, true)
                Os.setenv("GGML_HEXAGON_HOSTBUF", "1", true)
                Os.setenv("SD_CAPACITY_MARGIN_MB", "64", true)
                Os.setenv("GGML_HEXAGON_CONV2D", "1", true)
                Os.setenv("SD_TE_CUT_STRIDE", "24", true)
                Os.setenv("SD_HEXAGON_PARALLEL_LOAD", "1", true)
                Os.setenv("SD_PROFILE_SEGMENTS", "1", true)
            }
            System.load(File(dir, "libstable-diffusion.so").absolutePath)
            System.load(File(dir, "libiris_video.so").absolutePath)
            val arch = runCatching { DeviceProbe.htpArch(DeviceProbe.socModel()) }.getOrNull()
            hexArch = if (arch != null && File(dir, "libggml-htp-img-v$arch.so").isFile) "v$arch" else ""
            nativeReady = true
            loadError = null
            Log.i(TAG, "native ready arch=${hexArch.ifEmpty { "cpu-only" }}")
            null
        } catch (t: Throwable) {
            nativeReady = false
            loadError = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "load native failed", t)
            loadError
        }
    }

    /** 返回结果 MP4 文件；失败抛异常，异常信息带 sd.cpp 最近日志。 */
    fun generate(
        context: Context,
        modelId: String,
        prompt: String,
        negative: String,
        width: Int,
        height: Int,
        frames: Int,
        fps: Int,
        seed: Long,
        sampler: String,
        initImagePath: String?,
        useCpu: Boolean,
        onProgress: (Int, Int) -> Unit,
        onStatus: (String) -> Unit,
    ): File {
        cancelled = false
        val model = VideoCatalog.all().firstOrNull { it.id == modelId }
            ?: error("未知视频模型：$modelId")
        if (!VideoCatalog.canRunInApp(modelId)) error("「${model.name}」暂不支持在 IRIDIS 内直接生成")
        val files = modelFiles(context, model) ?: error("「${model.name}」文件不完整，请先在卡片上重新下载")
        ensureNative(context)?.let { error(it) }

        val is14b = modelId == VideoCatalog.WAN22_14B_I2V.id
        val steps = 4
        val cfg = 1.0f
        val sigmas = TURBO_SIGMAS
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        // 首帧：Wan 14B I2V 必需；Wan 5B 可选用作 I2V 起始画面。主进程已经按目标宽高裁剪好 PNG。
        var initRgb: ByteArray? = null
        var initW = 0
        var initH = 0
        if (!initImagePath.isNullOrBlank()) {
            val f = File(initImagePath)
            if (!f.isFile) error("首帧图片不存在：$initImagePath")
            val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: error("首帧图片解码失败")
            val scaled = if (bmp.width == width && bmp.height == height) bmp else {
                val s = Bitmap.createScaledBitmap(bmp, width, height, true).also { if (it !== bmp) bmp.recycle() }
                s
            }
            initRgb = Mp4Writer.bitmapToRgb(scaled)
            initW = scaled.width
            initH = scaled.height
            scaled.recycle()
        } else if (is14b) {
            error("Wan 2.2 14B（I2V）必须选择首帧图片")
        }

        val workDir = File(context.cacheDir, "video-out").apply { mkdirs() }
        val raw = File(workDir, "frames-${System.nanoTime()}.nmv")
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(context.cacheDir, "shared/VID_${stamp}.mp4").apply { parentFile?.mkdirs() }
        val rawPath = raw.absolutePath
        val progress = object : VideoNative.Progress {
            override fun onProgress(step: Int, steps: Int) {
                if (!cancelled) onProgress(step, steps)
            }
        }

        fun attempt(backend: String, paramsBackend: String, tag: String): String? {
            if (cancelled) return "已取消"
            onStatus("加载模型（$tag）…")
            val h = VideoNative.nativeCreate(
                files.diffusion, files.highNoise ?: "", files.t5, files.vae ?: "", files.taesd,
                backend, paramsBackend, threads, true, if (backend.contains("HTP")) hexArch else "",
            )
            if (h == 0L) {
                val err = runCatching { VideoNative.nativeLastError() }.getOrDefault("").ifBlank { "new_sd_ctx 失败" }
                Log.w(TAG, "create $tag failed: $err")
                return err
            }
            handle = h
            return try {
                onStatus(if (is14b) "Wan 2.2 14B I2V 生成中（$tag）…" else "Wan 2.2 Turbo 5B 生成中（$tag）…")
                val ok = VideoNative.nativeGenerate(
                    h, prompt, negative, width, height, frames, fps, steps, cfg, seed,
                    sigmas, sampler, initRgb, initW, initH, 1.0f, rawPath, progress,
                )
                if (ok) null else {
                    val err = runCatching { VideoNative.nativeLastError() }.getOrDefault("").ifBlank { "generate_video 失败" }
                    Log.w(TAG, "generate $tag failed: $err")
                    err
                }
            } finally {
                handle = 0L
                runCatching { VideoNative.nativeFree(h) }
            }
        }

        val htpBackend = "diffusion=HTP0,te=CPU,vae=CPU"
        val htpParams = "diffusion=disk,te=cpu,vae=cpu"
        var err: String?
        if (useCpu || hexArch.isEmpty()) {
            onStatus(if (hexArch.isEmpty()) "未检测到可用 Hexagon NPU，改用 CPU 生成（会很慢）…" else "使用 CPU 兼容模式…")
            err = attempt("cpu", "", "CPU")
        } else {
            err = attempt(htpBackend, htpParams, "NPU")
            if (err != null && !cancelled) {
                // NPU 上下文创建失败（缺算子 / HTP 内存不足）时自动回退 CPU；生成阶段失败不再自动回退，避免用户等两次。
                onStatus("NPU 加载失败，回退 CPU（会明显更慢）：$err")
                Log.w(TAG, "HTP failed, fallback CPU: $err")
                err = attempt("cpu", "", "CPU")
            }
        }
        if (err != null || cancelled) {
            runCatching { raw.delete() }
            error(if (cancelled) "已取消生成" else err ?: "生成失败")
        }
        if (!raw.isFile || raw.length() <= 12) {
            runCatching { raw.delete() }
            error("模型没有输出任何视频帧")
        }
        onStatus("正在编码 MP4（$width×$height · $fps fps · $frames 帧）…")
        return try {
            Mp4Writer.writeRaw(raw, out)
            if (cancelled) {
                runCatching { out.delete() }
                error("已取消生成")
            }
            out
        } catch (t: Throwable) {
            runCatching { out.delete() }
            throw t
        } finally {
            runCatching { raw.delete() }
        }
    }

    fun cancel() {
        cancelled = true
        val h = handle
        if (h != 0L) runCatching { VideoNative.nativeCancel(h) }
    }

    fun release() {
        cancel()
        handle = 0L
    }
}
