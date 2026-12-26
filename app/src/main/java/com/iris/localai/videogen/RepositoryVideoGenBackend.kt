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
        // H3 (带声音) first, then the faster Wan 5B text-to-video, then Wan 14B I2V (needs a first frame).
        val order = listOf(VideoCatalog.MINIMAX_H3_FAST.id, VideoCatalog.WAN22_TURBO_5B.id, VideoCatalog.WAN22_14B_I2V.id)
        val all = order.mapNotNull { id ->
            if (id !in dl || !VideoCatalog.canRunInApp(id)) return@mapNotNull null
            val m = VideoCatalog.sourceModels.firstOrNull { it.id == id } ?: return@mapNotNull null
            val spec = VideoCatalog.sourceSpec(id)
            VideoGenBackend.Model(
                id = m.id, name = m.name,
                width = spec?.first ?: 832, height = spec?.second ?: 480,
                needsImage = VideoCatalog.needsInitImage(id),
            )
        }
        // 3.7.124：H3 在总内存不足的机型上不参与自动选择（聊天自动改用 Wan 5B）；若只下载了 H3，则保留它让 generate 返回具体内存不足原因。
        val fits = all.filter { it.id != VideoCatalog.MINIMAX_H3_FAST.id || H3VideoEngine.memoryBlockReason(context, it.id) == null }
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
        val isH3 = model.id == VideoCatalog.MINIMAX_H3_FAST.id
        if (isH3) H3VideoEngine.memoryBlockReason(context, model.id)?.let { msg ->
            return Result.failure(IllegalStateException(msg))
        }
        val fps = VideoCatalog.directFps(model.id)
        // H3 needs multiples of 32; Wan 2.2 is happiest at multiples of 32 too.
        val w = width.coerceAtLeast(320).let { it - (it % 32) }
        val h = height.coerceAtLeast(320).let { it - (it % 32) }
        val frames = if (isH3) {
            // 3s @ 24fps → 73 frames (the 17k+5 grid); clamp to what this device's HTP can hold at this size.
            VideoCatalog.fitH3Frames(w, h, (durationSec * fps).roundToInt() + 1)
        } else {
            val secs = durationSec.roundToInt().coerceIn(1, VideoCatalog.directMaxSeconds(model.id))
            secs * fps + 1
        }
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