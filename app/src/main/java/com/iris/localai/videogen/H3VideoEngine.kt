package com.iris.localai.videogen

import android.app.ActivityManager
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
import kotlin.random.Random

/**
 * 3.7.122：在 `:imagegen` 进程里用 Nightmare 的 libdit_engine.so（ABI 111）直接跑 MiniMax H3（带声音）。
 * 模型文件：dit.gguf + llm.gguf(Qwen3-VL-4B) + vae.gguf + audio_vae.safetensors + clipproj.safetensors；
 * 运行环境：assets/ditlibs 下的 Hexagon 骨骼解包到 filesDir/ditlibs，ADSP_LIBRARY_PATH 指向它；
 * 输出：Mp4Writer 编码视频轨 + AudioMuxPcm 合入 H3 生成的 NMA1 音轨。
 */
internal object H3VideoEngine {
    private const val TAG = "IrisH3Video"
    private const val SKEL_ARCHES = "69,73,75,79,81,85"
    private const val MIN_ARCH = 75

    @Volatile private var handle = 0L
    @Volatile private var cancelled = false
    @Volatile private var runtimeReady: String? = null
    @Volatile private var runtimeError: String? = null

    data class ModelFiles(
        val diffusion: String,
        val llm: String,
        val vae: String,
        val audioVae: String,
        val clipProj: String,
    )

    /** 3.7.124：H3 模型 17.53GB，16GB 内存机型加载时会被系统 LMK 杀掉（表现为 0% 卡住后「内存不足/进程已退出」）。
     * 总内存不够 weights + 3GB 余量时直接返回原因，让聊天自动改用 Wan 5B、AI 视频页给出明确提示。 */
    fun memoryBlockReason(context: Context, modelId: String): String? {
        if (modelId != VideoCatalog.MINIMAX_H3_FAST.id) return null
        val model = VideoCatalog.sourceModels.firstOrNull { it.id == modelId } ?: return null
        val weights = model.files.sumOf { it.size }
        if (weights <= 0L) return null
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val mi = ActivityManager.MemoryInfo()
        if (runCatching { am.getMemoryInfo(mi) }.isFailure || mi.totalMem <= 0L) return null
        val reserve = 3L * 1024 * 1024 * 1024
        val need = weights + reserve
        if (mi.totalMem >= need) return null
        fun gb(b: Long) = String.format(Locale.US, "%.1f", b / 1_000_000_000.0)
        return "本机内存不足：MiniMax H3 模型约 ${gb(weights)} GB，需要总内存至少 ${gb(need)} GB（当前 ${gb(mi.totalMem)} GB）；" +
            "H3 建议 24GB 内存机型，请改用 Wan 2.2 Turbo 5B（约 6.7GB）生成视频。"
    }

    fun modelFiles(context: Context, model: ImageModel): ModelFiles? {
        val root = VideoStorage.rootForModel(context, model) ?: return null
        fun path(suffix: String): String? =
            model.files.firstOrNull { it.path.endsWith(suffix) }?.let { rf ->
                File(root, rf.path).takeIf { it.isFile && it.length() > 0 }?.absolutePath
            }
        return ModelFiles(
            diffusion = path("/dit.gguf") ?: return null,
            vae = path("/vae.gguf") ?: return null,
            audioVae = path("/audio_vae.safetensors") ?: return null,
            clipProj = path("/clipproj.safetensors") ?: return null,
            llm = path("/llm.gguf") ?: return null,
        )
    }

    /** 把 APK assets/ditlibs 里的 Hexagon 骨骼解包到 filesDir/ditlibs；每个文件按大小校验。 */
    @Synchronized
    private fun ensureRuntime(context: Context): String {
        runtimeReady?.let { return it }
        runtimeError?.let { error(it) }
        val dir = File(context.filesDir, "ditlibs").apply { mkdirs() }
        return try {
            val names = context.assets.list("ditlibs").orEmpty().filter { it.endsWith(".so") }
            if (names.isEmpty()) error("安装包缺少 assets/ditlibs Hexagon 骨骼文件")
            val version = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toString()
            }.getOrDefault("1")
            val marker = File(dir, ".version")
            val sameVersion = runCatching { marker.readText().trim() == version }.getOrDefault(false)
            for (name in names) {
                val dst = File(dir, name)
                if (sameVersion && dst.isFile && dst.length() > 0) continue
                context.assets.open("ditlibs/$name").use { input ->
                    val tmp = File(dir, "$name.tmp")
                    tmp.outputStream().use { out -> input.copyTo(out) }
                    if (!tmp.renameTo(dst)) {
                        tmp.copyTo(dst, overwrite = true)
                        tmp.delete()
                    }
                }
            }
            runCatching { marker.writeText(version) }
            runtimeReady = dir.absolutePath
            dir.absolutePath
        } catch (t: Throwable) {
            runtimeError = "解包 H3 Hexagon 骨骼失败：${t.message ?: t.javaClass.simpleName}"
            error(runtimeError!!)
        }
    }

    /** 返回结果 MP4 文件；失败抛异常，异常信息带引擎最近错误/日志尾部。 */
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
        if (modelId != VideoCatalog.MINIMAX_H3_FAST.id) error("H3 引擎只支持 MiniMax H3（带声音）")
        if (!VideoCatalog.canRunInApp(modelId)) error("「${model.name}」暂不支持在 IRIDIS 内直接生成")
        memoryBlockReason(context, modelId)?.let { error(it) }
        if (useCpu) error("MiniMax H3 只支持骁龙 NPU（HTP v79+），不支持 CPU 模式；请关闭高级设置里的 CPU 兼容模式")
        val htp = runCatching { DeviceProbe.htpArch(DeviceProbe.socModel()) }.getOrNull()
        if (htp != null && htp < MIN_ARCH) {
            error("MiniMax H3 需要骁龙 8 Gen 3 及以上的 Hexagon NPU（HTP v$MIN_ARCH+，当前设备 HTP v$htp）")
        }
        val files = modelFiles(context, model) ?: error("「${model.name}」文件不完整，请先在卡片上重新下载")
        H3Native.ensureLoaded(context)?.let { error(it) }
        val runtimeDir = ensureRuntime(context)
        val dir = File(context.applicationInfo.nativeLibraryDir)
        val enginePath = File(dir, "libdit_engine.so")
        if (!enginePath.isFile) error("缺少 libdit_engine.so（安装包不完整？）")

        // H3 的 17k+5 帧网格与 32 倍分辨率网格。
        if (frames < 5 || (frames - 5) % 17 != 0) error("MiniMax H3 帧数必须是 17k+5（如 22/39/56/73/124），当前 $frames")
        if (width % 32 != 0 || height % 32 != 0) error("MiniMax H3 宽高必须是 32 的倍数，当前 ${width}×${height}")
        val h3Tokens = (width / 32).toLong() * (height / 32).toLong() * VideoCatalog.h3LatentFrames(frames)
        val h3MaxTokens = VideoCatalog.h3MaxTokens()
        if (h3Tokens > h3MaxTokens) {
            error("当前画幅/芯片下 H3 帧数过大（${width}×${height} ${frames} 帧 = $h3Tokens tokens，上限 $h3MaxTokens）；请缩短时长或降低分辨率")
        }

        // 运行时环境（与 Nightmare BackendProcess H3 一致）：DSP 骨骼目录 + HTP 版本。
        runCatching {
            val dsp = "$runtimeDir;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/dsp"
            Os.setenv("ADSP_LIBRARY_PATH", dsp, true)
            Os.setenv("DSP_LIBRARY_PATH", dsp, true)
            if (htp != null && htp.toString() in SKEL_ARCHES.split(",")) {
                Os.setenv("GGML_HEXAGON_ARCH", htp.toString(), true)
            }
        }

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
        }

        val wrappedPrompt = H3Prompt.build(prompt, frames, fps)
        val realSeed = if (seed > 0) seed else Random.nextLong(1, Long.MAX_VALUE)
        val workDir = File(context.cacheDir, "video-out").apply { mkdirs() }
        val tag = System.nanoTime()
        val raw = File(workDir, "h3-frames-$tag.nmv")
        val pcm = File(workDir, "h3-audio-$tag.pcm")
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(context.cacheDir, "shared/VID_${stamp}.mp4").apply { parentFile?.mkdirs() }
        val progress = object : H3Native.Progress {
            override fun onProgress(step: Int, steps: Int) {
                if (!cancelled) onProgress(step, steps)
            }
        }

        onStatus("加载 MiniMax H3 模型（NPU · dit/vae/音频 VAE/ClipProj）…")
        val h = H3Native.nativeCreate(
            enginePath.absolutePath, runtimeDir, files.diffusion, files.llm, files.vae,
            files.audioVae, files.clipProj, "diffusion=HTP0,te=CPU,vae=HTP0", 4,
        )
        if (h == 0L) {
            val err = runCatching { H3Native.nativeLastError() }.getOrDefault("")
                .ifBlank { "H3 引擎初始化失败（详情见 logcat IrisH3）" }
            error(err)
        }
        handle = h
        var ok = false
        var nativeErr = ""
        try {
            onStatus("MiniMax H3 生成中（NPU · 带声音）…")
            ok = H3Native.nativeGenerate(
                h, wrappedPrompt, negative.trim(), width, height, frames, fps, 4, 1.0f, realSeed,
                initRgb, initW, initH, raw.absolutePath, pcm.absolutePath, progress,
            )
            if (!ok) {
                nativeErr = runCatching { H3Native.nativeLastError() }.getOrDefault("")
                    .ifBlank { "H3 生成失败" }
            }
        } finally {
            handle = 0L
            runCatching { H3Native.nativeFree(h) }
        }
        if (!ok || cancelled || !raw.isFile || raw.length() <= 12) {
            runCatching { raw.delete() }
            runCatching { pcm.delete() }
            error(if (cancelled) "已取消生成" else nativeErr.ifBlank { "H3 没有输出任何视频帧" })
        }
        onStatus("正在编码 MP4（$width×$height · $fps fps · $frames 帧）…")
        return try {
            Mp4Writer.writeRaw(raw, out)
            if (cancelled) {
                runCatching { out.delete() }
                error("已取消生成")
            }
            if (pcm.isFile && pcm.length() > 20) {
                val muxed = AudioMuxPcm.muxPcm(out, pcm) { msg -> Log.i(TAG, msg) }
                Log.i(TAG, "audio muxed=$muxed")
            } else {
                Log.w(TAG, "H3 returned no audio stream; video is silent")
            }
            out
        } catch (t: Throwable) {
            runCatching { out.delete() }
            throw t
        } finally {
            runCatching { raw.delete() }
            runCatching { pcm.delete() }
        }
    }

    fun cancel() {
        cancelled = true
        val h = handle
        if (h != 0L) runCatching { H3Native.nativeCancel(h) }
    }

    fun release() {
        cancel()
        handle = 0L
    }
}