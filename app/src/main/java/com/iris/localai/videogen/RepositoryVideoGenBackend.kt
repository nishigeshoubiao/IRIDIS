package com.iris.localai.videogen

import android.content.Context
import android.os.Bundle
import com.iris.localai.IrisApp
import com.iris.localai.agent.tools.ChatModelYield
import com.iris.localai.agent.tools.VideoGenBackend
import com.iris.localai.imagegen.ImageGenEngines
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 3.7.123: generate_video's view of AI 视频 — downloaded runnable video models (MiniMax H3 with audio,
 * Wan 2.2 Turbo 5B, Wan 2.2 14B I2V), generation through the `:imagegen` process ([RemoteVideoGen]),
 * and saving the MP4 into the workspace `videos/VID_….mp4`. Mirrors RepositoryImageGenBackend.
 */
class RepositoryVideoGenBackend(
    private val context: Context,
    /** the chat model's unload / reload (shared with generate_image). */
    private val yielder: () -> ChatModelYield? = { null },
) : VideoGenBackend {

    override fun runnableModels(): List<VideoGenBackend.Model> {
        val dl = runCatching { VideoCatalog.downloadedVideo(context) }.getOrDefault(emptySet())
        // 3.7.205：仅 MobiInfer 0.5.16.1 的 MiniMax-H3 pi-H3 1.5 Q4（带声音）。
        val all = VideoCatalog.sourceModels.mapNotNull { m ->
            val id = m.id
            if (id !in dl || !VideoCatalog.canRunInApp(id)) return@mapNotNull null
            val spec = VideoCatalog.sourceSpec(id)
            VideoGenBackend.Model(
                id = m.id, name = m.name,
                width = spec?.first ?: 512, height = spec?.second ?: 288,
                needsImage = false,
            )
        }
        // 总内存不足的机型不参与自动选择；若已下载仍保留它，让 generate 返回具体内存不足原因。
        val fits = all.filter { H3PiVideoEngine.memoryBlockReason(context, it.id) == null }
        return fits.ifEmpty { all }
    }

    override suspend fun makeRoomAlways(): (suspend () -> Unit)? = yielder()?.yieldModel()

    override suspend fun releaseImageEngine() {
        runCatching { ImageGenEngines.get(context).releaseBlocking() }
    }

    override suspend fun generate(
        model: VideoGenBackend.Model, prompt: String, negative: String,
        width: Int, height: Int, durationSec: Float, seed: Long, initImagePath: String?,
        onProgress: (step: Int, total: Int) -> Unit, onStatus: (String) -> Unit,
    ): Result<File> {
        if (model.id != VideoCatalog.MINIMAX_H3_PI15.id) return Result.failure(IllegalStateException("未知视频模型：${model.id}"))
        H3PiVideoEngine.memoryBlockReason(context, model.id)?.let { msg ->
            return Result.failure(IllegalStateException(msg))
        }
        val fps = VideoCatalog.directFps(model.id)
        // pi-H3 1.5 官方规格：512×288（16:9）· 24fps · 4.5 秒（107 帧）或 6.6 秒（158 帧）。
        // 3.7.208：聊天 generate_video 传进来的时长按官方两档吸附，不再永远写死 158 帧（也不再报告虚假的 3.0s）。
        val w = 512
        val h = 288
        val frames = VideoCatalog.fitH3Frames(w, h, (durationSec * fps).roundToInt())
        val args = Bundle().apply {
            putString("model", model.id)
            putString("prompt", prompt.trim())
            putString("negative", negative.trim())
            putInt("width", w); putInt("height", h)
            putInt("frames", frames); putInt("fps", fps)
            putLong("seed", seed)
            putString("sampler", "euler")
            putString("init", initImagePath ?: "")
            putBoolean("useCpu", false)
        }
        return RemoteVideoGen.get(context).generate(args, onProgress, onStatus)
    }

    override fun save(mp4: File): File {
        val root = runCatching { (context.applicationContext as? IrisApp)?.container?.agent?.workspace?.value?.root }
            .getOrNull() ?: File(context.filesDir, "workspace")
        val dir = File(root, "videos").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var out = File(dir, "VID_$stamp.mp4")
        var n = 1
        while (out.exists()) out = File(dir, "VID_${stamp}_${n++}.mp4")
        mp4.copyTo(out, overwrite = true)
        runCatching { mp4.delete() }
        return out
    }

    override fun cancel() {
        runCatching { RemoteVideoGen.get(context).cancel() }
    }
}