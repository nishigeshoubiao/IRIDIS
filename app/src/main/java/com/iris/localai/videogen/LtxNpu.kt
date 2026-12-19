package com.iris.localai.videogen

import android.content.Context
import com.iris.localai.imagegen.DeviceProbe
import com.iris.localai.imagegen.ImageGenEngines
import com.iris.localai.imagegen.ImageGenFiles
import com.iris.localai.imagegen.ImageModel
import com.llmhub.llmhub.videogen.Mp4Writer
import com.llmhub.llmhub.videogen.SdCppNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * 3.7.16：完整 LTX-Video 2B QNN NPU 运行链路。
 * 复用 LLM-Hub 预编译 libllmhub_sdcpp.so（stable-diffusion.cpp + SD_LTXV_QNN）与 QAIRT 2.52 v81 运行库：
 * T5 文本编码在 CPU，4 个 transformer chunk 与 VAE 解码走 Hexagon HTP v81，输出帧由 MediaCodec 编成 MP4。
 */
object LtxNpu {
    private const val QNN_ASSET_DIR = "qnnlibs_ltx"
    private const val QNN_DIR_NAME = "ltx_qnn_252"

    /** LTX-Video 0.9.8 distilled 的 8 步 sigma 表。 */
    private val SIGMAS = floatArrayOf(1.0f, 0.9937f, 0.9875f, 0.9812f, 0.975f, 0.9094f, 0.725f, 0.4219f, 0f)

    @Volatile private var handle: Long = 0L

    fun shapeOf(model: ImageModel): Triple<Int, Int, Int>? = when (model.id) {
        VideoCatalog.LTX_V81_5S.id -> Triple(512, 320, 121)
        VideoCatalog.LTX_V81_768.id -> Triple(768, 512, 25)
        else -> null
    }

    fun runtimeProblem(context: Context): String? {
        val arch = DeviceProbe.htpArch(DeviceProbe.socModel())
        if (arch != 81) return "LTX-Video QNN 运行库按 HTP v81 打包（骁龙 8 Elite Gen 5）；当前芯片 HTP v${arch ?: "?"} 暂不匹配"
        if (context.assets.list(QNN_ASSET_DIR).orEmpty().none { it == "libQnnHtp.so" }) return "APK 内缺少 LTX QNN 运行库"
        return null
    }

    /** 把 APK 里的 QAIRT 2.52 v81 运行库释放到可执行目录（FastRPC 需要同目录的 Skel）。 */
    private fun stageQnn(context: Context): File {
        val dir = File(context.filesDir, QNN_DIR_NAME).apply { mkdirs() }
        for (name in context.assets.list(QNN_ASSET_DIR).orEmpty().filter { it.endsWith(".so") }) {
            val target = File(dir, name)
            if (target.isFile && target.length() > 0L) continue
            context.assets.open("$QNN_ASSET_DIR/$name").use { input -> target.outputStream().use { input.copyTo(it) } }
            target.setReadable(true, false)
            target.setExecutable(true, false)
        }
        return dir
    }

    private fun performanceCores(): Int {
        val maxFreqs = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { cpu ->
            runCatching { File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }
        val fastest = maxFreqs.maxOrNull() ?: return Runtime.getRuntime().availableProcessors()
        return maxFreqs.count { it >= fastest * 3 / 4 }
    }

    suspend fun generate(
        context: Context,
        model: ImageModel,
        prompt: String,
        negative: String,
        steps: Int,
        cfg: Float,
        seed: Long?,
        outWidth: Int,
        outHeight: Int,
        outFps: Int,
        onStage: (String) -> Unit,
        onProgress: (Int, Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            runtimeProblem(context)?.let { error(it) }
            val root = VideoStorage.rootForModel(context, model) ?: run {
                val r = VideoStorage.downloadRoot(context, model)
                val missing = model.files.filter { rf -> File(r, rf.path).let { f -> !f.isFile || f.length() != rf.size } }.map { it.path.substringAfterLast('/') }
                error("LTX 模型文件不完整${if (missing.isNotEmpty()) "，缺少：${missing.take(3).joinToString()}" else ""}（请回到模型卡片重新下载或导入模型）")
            }
            val (w, h, frames) = shapeOf(model) ?: error("不是 LTX-Video 模型")
            val n = steps.coerceIn(4, 8)
            val sig = FloatArray(n + 1) { i ->
                if (i == n) 0f else SIGMAS[(i * (SIGMAS.size - 1).toFloat() / (n - 1).coerceAtLeast(1)).toInt().coerceIn(0, SIGMAS.lastIndex)]
            }
            val shared = File(root, "_shared")
            val stub = File(shared, "ltxv_qnn_stub.safetensors")
            val t5 = File(shared, "t5xxl_fp16-q4_0.gguf")
            val vae = File(shared, "ltxv_0.9.5_vae_fp16.safetensors")
            val graphDir = ImageGenFiles.modelDir(root, model)
            check(stub.isFile && t5.isFile && vae.isFile) { "缺少 T5 文本编码器或 VAE 配套文件，请重新下载模型卡片或导入模型" }

            // 先释放生图 NPU 图（≈1.1 GB），给 LTX 权重腾内存
            runCatching { ImageGenEngines.get(context).release() }
            onStage("加载 LTX-Video NPU 运行库…")
            SdCppNative.ensureLoaded()
            val libDir = stageQnn(context)
            // 预加载 HTP v81 Stub（libQnnHtp.so 会按名字 dlopen 它；已加载库可按 soname 命中）
            runCatching { System.load(File(libDir, "libQnnHtpV81Stub.so").absolutePath) }
            val threads = performanceCores().coerceIn(2, 8)
            val args = "ltxv_qnn_dir=${graphDir.absolutePath},ltxv_qnn_lib_dir=${libDir.absolutePath}"
            onStage("加载 LTX-Video 2B（4 个 QNN chunk + T5 + VAE）…")
            val h0 = SdCppNative.nativeCreate(stub.absolutePath, t5.absolutePath, vae.absolutePath, "CPU", threads, false, args)
            if (h0 == 0L) error(SdCppNative.nativeLastError().ifBlank { "LTX-Video NPU 模型加载失败" })
            handle = h0
            try {
                val callback = object : SdCppNative.Callback {
                    override fun onProgress(step: Int, steps2: Int) {
                        onStage("NPU 去噪 $step/$steps2")
                        onProgress(step, steps2)
                    }
                    override fun onStage(stage: Int) {
                        when (stage) {
                            SdCppNative.STAGE_ENCODING_PROMPT -> onStage("T5 文本编码…")
                            SdCppNative.STAGE_DECODING -> onStage("VAE 解码（NPU/CPU）…")
                        }
                    }
                }
                val seedValue = seed?.takeIf { it >= 0 } ?: Random.nextLong(0, Int.MAX_VALUE.toLong())
                onStage(if (frames > 25) "NPU 生成 5 秒 121 帧…" else "NPU 生成 768×512 25 帧…")
                val result = SdCppNative.nativeGenerate(
                    h0, prompt.trim(), negative.trim(), w, h, frames, 24, n, cfg.coerceAtLeast(1f), seedValue, sig,
                    null, 0, 0, 1f, null, null, null, callback,
                ) ?: error(SdCppNative.nativeLastError().ifBlank { "LTX-Video 生成失败" })
                val header = ByteBuffer.wrap(result[0]).order(ByteOrder.LITTLE_ENDIAN)
                val ow = header.int
                val oh = header.int
                val ofps = header.int.takeIf { it > 0 } ?: 24
                val framesOut = result.drop(1)
                check(framesOut.isNotEmpty()) { "LTX 没有返回视频帧" }
                val evenW = outWidth.coerceAtLeast(64).let { it - (it % 2) }
                val evenH = outHeight.coerceAtLeast(64).let { it - (it % 2) }
                val targetFps = outFps.coerceIn(4, 30)
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                val out = File(context.cacheDir, "shared/LTX_${stamp}.mp4").apply { parentFile?.mkdirs() }
                if (evenW == ow && evenH == oh) {
                    onStage("编码 MP4（${framesOut.size} 帧 · $ow×$oh · ${targetFps}fps）…")
                    Mp4Writer.write(framesOut, ow, oh, targetFps, out)
                } else {
                    onStage("缩放输出 $evenW×$evenH 并编码 MP4（${framesOut.size} 帧 · ${targetFps}fps）…")
                    val scaledFrames = framesOut.map { rgb ->
                        val src = Mp4Writer.toBitmap(rgb, ow, oh)
                        val scaled = android.graphics.Bitmap.createScaledBitmap(src, evenW, evenH, true)
                        if (scaled !== src) src.recycle()
                        val outRgb = Mp4Writer.bitmapToRgb(scaled)
                        scaled.recycle()
                        outRgb
                    }
                    Mp4Writer.write(scaledFrames, evenW, evenH, targetFps, out)
                }
                out
            } finally {
                val h = handle
                handle = 0L
                if (h != 0L) runCatching { SdCppNative.nativeFree(h) }
            }
        }
    }

    fun cancel() {
        val h = handle
        if (h != 0L) runCatching { SdCppNative.nativeCancel(h) }
    }
}
