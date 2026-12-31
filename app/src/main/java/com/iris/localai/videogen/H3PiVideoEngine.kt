package com.iris.localai.videogen

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.iris.localai.imagegen.DeviceProbe
import com.iris.localai.imagegen.ImageModel
import com.iris.localai.imagegen.MossNpuNative
import com.iris.localai.imagegen.MossNpuNative.ensureLoaded
import com.iris.localai.imagegen.MossNpuNative.supported
import com.mobiinfer.demo.H3VideoMuxer
import com.mobiinfer.demo.ImageEngine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * 3.7.205：MobiInfer v0.5.16.1 新增的 MiniMax-H3 pi-H3 1.5 Q4（video + audio）视频管线。
 *
 * 与 Nightmare 的 FastH3（libdit_engine.so）不同，这个官方打包走 MobiInfer 的
 * libimagegen.so + libstable-diffusion.so 视频 C API：
 *  - DiT / 视频 VAE 走 Hexagon HTP0（maxVram=4，disablePrefetch，paramsBackend=diffusion=disk,te=cpu,vae=disk）
 *  - Qwen3-VL-4B 文本编码器走 CPU；音频 VAE + ClipProj + pi-H3 2-step adapter 一起加载
 *  - 返回 RGB 帧 + Float PCM，由 [H3VideoMuxer] 用 MediaCodec 合成 H.264 + AAC MP4
 */
internal object H3PiVideoEngine {
    private const val TAG = "IrisH3PiVideo"

    @Volatile private var cancelled = false
    @Volatile private var engine: ImageEngine? = null
    @Volatile private var archArg = ""

    data class ModelFiles(
        val diffusion: String,
        val llm: String,
        val vae: String,
        val clipProj: String,
        val llmVision: String,
        val audioVae: String,
        val adapter: String,
    )

    /** 只拦总内存 < 12GB 的机型；16GB 级旗舰（8 Elite 5）允许尝试。 */
    fun memoryBlockReason(context: Context, modelId: String): String? {
        if (modelId != VideoCatalog.MINIMAX_H3_PI15.id) return null
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val mi = ActivityManager.MemoryInfo()
        if (runCatching { am.getMemoryInfo(mi) }.isFailure || mi.totalMem <= 0L) return null
        if (mi.totalMem >= 12L * 1024 * 1024 * 1024) return null
        return "本机内存不足：MiniMax-H3 pi-H3 1.5 需要 12GB 以上总内存（建议 16GB 及以上），当前 ${String.format(Locale.US, "%.1f", mi.totalMem / 1_000_000_000.0)} GB"
    }

    fun modelFiles(context: Context, model: ImageModel): ModelFiles? {
        val root = VideoStorage.rootForModel(context, model) ?: return null
        fun path(suffix: String): String? =
            model.files.firstOrNull { it.path.endsWith(suffix) }?.let { rf ->
                File(root, rf.path).takeIf { it.isFile && it.length() > 0 }?.absolutePath
            }
        return ModelFiles(
            diffusion = path("/dit_pi15.gguf") ?: return null,
            llm = path("/qwen3vl_4b.gguf") ?: return null,
            vae = path("/video_vae.safetensors") ?: return null,
            clipProj = path("/clip_proj.safetensors") ?: return null,
            llmVision = path("/mmproj_qwen3vl.gguf") ?: return null,
            audioVae = path("/audio_vae.safetensors") ?: return null,
            adapter = path("/pi15_adapter.safetensors") ?: return null,
        )
    }

    /** 17k+5 帧网格（与 FastH3 相同）：22/39/56/73/90/107/124/141/158。 */
    private val FRAME_GRID = intArrayOf(22, 39, 56, 73, 90, 107, 124, 141, 158)
    private fun snapFrames(want: Int): Int = FRAME_GRID.minByOrNull { kotlin.math.abs(it - want) } ?: 158

    private fun ensureEngine(context: Context): ImageEngine {
        engine?.let { return it }
        // 若同一 :imagegen 进程里之前的 MOSS 生图初始化失败过，清掉 initFailed 再复用其加载好的 libimagegen/libstable-diffusion。
        runCatching { MossNpuNative.clearInitFailureForVideo() }
        ensureLoaded(context)?.let { error(it) }
        val e = ImageEngine()
        engine = e
        return e
    }

    /** 返回结果 MP4 文件；失败抛异常。 */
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
        if (modelId != VideoCatalog.MINIMAX_H3_PI15.id) error("H3 pi-H3 引擎只支持 MiniMax-H3 pi-H3 1.5")
        if (!VideoCatalog.canRunInApp(modelId)) error("「${model.name}」暂不支持在 IRIDIS 内直接生成")
        memoryBlockReason(context, modelId)?.let { error(it) }
        if (useCpu) error("MiniMax-H3 pi-H3 1.5 需要骁龙 Hexagon NPU（HTP v79+），不支持 CPU 模式")
        val htp = runCatching { DeviceProbe.htpArch(DeviceProbe.socModel()) }.getOrNull()
        if (!supported || htp == null) error(MossNpuNative.NO_ARCH)
        val files = modelFiles(context, model) ?: error("「${model.name}」文件不完整，请先在卡片上重新下载")
        val e = ensureEngine(context)
        val dir = File(context.applicationInfo.nativeLibraryDir)
        archArg = if (File(dir, "libggml-htp-img-v$htp.so").isFile) "v$htp" else ""

        val w = width.coerceAtLeast(256).let { it - (it % 32) }.coerceAtMost(512)
        val h = height.coerceAtLeast(288).let { it - (it % 32) }.coerceAtMost(288)
        val f = snapFrames(frames.coerceAtLeast(22))
        val realSeed = if (seed >= 0) seed else Random.nextLong(1, Long.MAX_VALUE)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        val started = System.currentTimeMillis()
        // 3.7.208：原生视频 C API 没有逐步回调，用后台计时线程持续上报估算百分比（1..95），
        // 避免进度条只会 0%→50%→100%。107 帧按官方约 8.5 分钟、158 帧约 10.5 分钟估算。
        val tickerStop = java.util.concurrent.atomic.AtomicBoolean(false)
        val estimateSec = if (f <= 107) 510.0 else 630.0
        val ticker = Thread {
            while (!tickerStop.get() && !cancelled && !Thread.currentThread().isInterrupted) {
                try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
                if (tickerStop.get() || cancelled) break
                val elapsed = (System.currentTimeMillis() - started) / 1000.0
                val pct = (95.0 * elapsed / (estimateSec * 0.85)).toInt().coerceIn(1, 95)
                runCatching { onProgress(pct, 100) }
            }
        }.apply { isDaemon = true; start() }
        onStatus("加载 MiniMax-H3 pi-H3 1.5（DiT/VAE → NPU，TE → CPU，4GB 级显存预算）…")
        onProgress(1, 100)
        // libimagegen 的全局 g_ctx 若仍被之前的 MOSS/其他会话占用，先释放。
        runCatching { e.nativeFree() }
        val okInit = try {
            runCatching {
                e.nativeInitVideo(
                    files.diffusion, files.llm, files.vae, files.clipProj,
                    files.llmVision, files.audioVae, files.adapter,
                    "4", true, "diffusion=disk,te=cpu,vae=disk",
                    threads, "diffusion=HTP0,te=cpu,vae=HTP0", archArg,
                )
            }.getOrElse {
                Log.w(TAG, "nativeInitVideo threw", it)
                error("MiniMax-H3 pi-H3 初始化失败：${it.message ?: it.javaClass.simpleName}")
            }
        } catch (t: Throwable) {
            tickerStop.set(true); ticker.interrupt()
            throw t
        }
        if (!okInit) {
            tickerStop.set(true); ticker.interrupt()
            val err = runCatching { e.nativeLastError() }.getOrDefault("").ifBlank { "unknown" }
            runCatching { e.nativeFree() }
            error("MiniMax-H3 pi-H3 初始化失败：$err")
        }

        onStatus("MiniMax-H3 pi-H3 生成中（${w}×${h} · ${f} 帧 @${fps}fps · 视频+音频）…")
        onProgress(6, 100)
        try {
            val raw = e.nativeGenerateVideo(
                prompt.trim(), w, h, f, fps, 2, 1.0f, realSeed,
                floatArrayOf(1.0f, 0.8571429f, 0.0f), 320, 288, true,
            ) ?: run {
                val err = runCatching { e.nativeLastError() }.getOrDefault("").ifBlank { "没有返回结果" }
                error("MiniMax-H3 pi-H3 生成失败：$err")
            }
            if (cancelled) error("已取消生成")
            val rgb = raw.getOrNull(0) as? ByteArray ?: error("MiniMax-H3 pi-H3 返回的视频帧为空")
            val pcm = raw.getOrNull(1) as? FloatArray ?: FloatArray(0)
            val meta = raw.getOrNull(2) as? LongArray ?: error("MiniMax-H3 pi-H3 返回元数据缺失")
            if (meta.size < 8) error("MiniMax-H3 pi-H3 返回元数据不完整")
            val outW = meta[0].toInt(); val outH = meta[1].toInt(); val outF = meta[2].toInt(); val outFps = meta[3].toInt()
            val sampleRate = meta[4].toInt(); val channels = meta[5].toInt(); val sampleCount = meta[6]
            tickerStop.set(true); ticker.interrupt()
            onProgress(96, 100)
            onStatus("正在封装 MP4（${outW}×${outH} · ${outFps} fps · ${outF} 帧 · 音频 ${sampleCount} 样本 @${sampleRate}Hz）…")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val out = File(context.cacheDir, "shared/VID_${stamp}.mp4").apply { parentFile?.mkdirs() }
            val muxed = H3VideoMuxer.mux(rgb, outW, outH, outF, outFps, pcm, sampleRate, channels, sampleCount, out)
            if (!muxed || !out.isFile || out.length() <= 0L) {
                runCatching { out.delete() }
                error("MiniMax-H3 pi-H3 视频封装 MP4 失败")
            }
            onProgress(100, 100)
            Log.i(TAG, "done ${outW}x${outH} ${outF}f@${outFps} audio=${sampleCount}x${channels}@${sampleRate} in ${System.currentTimeMillis() - started}ms -> ${out.absolutePath}")
            return out
        } finally {
            tickerStop.set(true); ticker.interrupt()
            runCatching { e.nativeFree() }
        }
    }

    fun cancel() {
        cancelled = true
    }

    fun release() {
        cancelled = true
        runCatching { engine?.nativeFree() }
        engine = null
    }
}
