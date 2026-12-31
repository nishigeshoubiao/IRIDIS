package com.iris.localai.videogen

import android.content.Context
import com.iris.localai.imagegen.Backend
import com.iris.localai.imagegen.ImageCatalog
import com.iris.localai.imagegen.ImageModel
import com.iris.localai.imagegen.RemoteFile
import com.iris.localai.imagegen.Tier
import java.io.File

/**
 * 3.7.205 AI 视频页模型目录（按用户要求彻底替换为 MobiInfer 0.5.16.1 官方视频管线）：
 * - 删除原 Wan 2.2 Turbo 5B / Wan 2.2 14B(I2V) / Nightmare FastH3 / Neodragon 四组下载与推理；
 * - 仅保留 MobiInfer 0.5.16.1 新增的 MiniMax-H3 pi-H3 1.5 Q4（2-step video+audio，官方 512×288 158 帧 24fps）；
 * - 下载源为国内可直连的 ModelScope；运行库为 libimagegen.so + libstable-diffusion.so（不再需要 libdit_engine.so / libiris_h3.so / libiris_video.so）；
 * - 页面位置、下载卡片、进度、取消、历史记录、分享等交互与原来一致；
 * - 另保留本地生图模型（Z-Image Turbo / SD1.5）的「关键帧动画」作为独立功能。
 */
object VideoCatalog {
    private fun ms(repo: String, file: String) = "https://modelscope.cn/models/$repo/resolve/master/$file"

    /** MobiInfer v0.5.16.1 官方唯一视频模型：MiniMax-H3 pi-H3 1.5 Q4（约 21.09 GB，含视频+音频）。 */
    val MINIMAX_H3_PI15 = ImageModel(
        id = "minimax-h3-pi15-q4", tier = Tier.HIGH, name = "MiniMax-H3 pi-H3 1.5 Q4（带声音）", backend = Backend.SDCPP,
        files = listOf(
            RemoteFile(
                ms("fengerhu1/MiniMax-H3-GGUF", "minimax_h3_fl2va_pruned-Q4_K_M.gguf"), 11_420_663_904L,
                "minimax-h3-pi15-q4/dit_pi15.gguf",
            ),
            RemoteFile(
                ms("Qwen/Qwen3-VL-4B-Instruct-GGUF", "Qwen3VL-4B-Instruct-Q4_K_M.gguf"), 2_497_281_664L,
                "minimax-h3-pi15-q4/qwen3vl_4b.gguf",
            ),
            RemoteFile(
                ms("fengerhu1/MiniMax-H3-GGUF", "vae/minimax_h3_video_vae_fp16.safetensors"), 5_207_808_496L,
                "minimax-h3-pi15-q4/video_vae.safetensors",
            ),
            RemoteFile(
                ms("fengerhu1/MiniMax-H3-GGUF", "vae/minimax_h3_audio_vae_fp32.safetensors"), 605_254_808L,
                "minimax-h3-pi15-q4/audio_vae.safetensors",
            ),
            RemoteFile(
                ms("fengerhu1/MiniMax-H3-GGUF", "mmh3-4b-ClipProj-v3.1.safetensors"), 26_256_128L,
                "minimax-h3-pi15-q4/clip_proj.safetensors",
            ),
            RemoteFile(
                ms("Qwen/Qwen3-VL-4B-Instruct-GGUF", "mmproj-Qwen3VL-4B-Instruct-F16.gguf"), 836_180_256L,
                "minimax-h3-pi15-q4/mmproj_qwen3vl.gguf",
            ),
            RemoteFile(
                ms("fengerhu1/MiniMax-H3-GGUF", "pi_h3_1_5_2step_adapter/diffusion_pytorch_model.safetensors"), 503_383_808L,
                "minimax-h3-pi15-q4/pi15_adapter.safetensors",
            ),
        ),
        fixedSize = null, defaultSteps = 2, defaultCfg = 1f,
        note = "MobiInfer 0.5.16.1 官方视频管线 · 21.09 GB · 512×288 4.5/6.6 秒 · 视频+音频 · 可直接生成",
        licenseNote = "限非美/英/韩/欧盟地区使用",
        licenseUrl = "https://huggingface.co/MiniMaxAI/MiniMax-H3/blob/main/LICENSE",
    )

    val sourceModels: List<ImageModel> = listOf(MINIMAX_H3_PI15)
    val directModels: Set<String> = setOf(MINIMAX_H3_PI15.id)

    fun all(): List<ImageModel> = sourceModels + localModels

    /** 兼容入口：当前唯一的视频模型。 */
    fun defaultModel(): ImageModel = MINIMAX_H3_PI15

    fun canRunInApp(id: String?): Boolean = id != null && id in directModels

    fun isSourceOnly(id: String?): Boolean = id != null && sourceModels.any { it.id == id }

    /** 旧 Nightmare 专属模型已全部移除。 */
    fun isNightmareOnly(id: String?): Boolean = false

    /** 当前视频模型固定 512×288（16:9）/ 24fps；时长可选官方 107 帧（4.5 秒）或 158 帧（6.6 秒）。 */
    fun sourceSpec(id: String?): Triple<Int, Int, Int>? =
        if (id == MINIMAX_H3_PI15.id) Triple(512, 288, 158) else null

    fun directFps(id: String?): Int = 24

    fun directMaxSeconds(id: String?): Int = 7

    /** 官方 App 提供的两档：107 帧（4.5 秒）与 158 帧（6.6 秒）；pi-H3 1.5 默认 158 帧。 */
    val H3_FRAMES: List<Int> = listOf(107, 158)
    const val H3_MAX_TOKENS: Long = 8_800L
    const val H3_LOW_ARCH_MAX_TOKENS: Long = 7_100L
    fun h3MaxTokens(): Long = H3_MAX_TOKENS
    fun h3LatentFrames(frames: Int): Int = 5 * ((frames - 5) / 17) + 2

    fun directFramesOptions(id: String?, width: Int, height: Int, maxTokens: Long = H3_MAX_TOKENS): List<Int> =
        if (id == MINIMAX_H3_PI15.id) H3_FRAMES else emptyList()

    fun defaultFrames(id: String?, width: Int, height: Int, maxTokens: Long = H3_MAX_TOKENS): Int =
        if (id == MINIMAX_H3_PI15.id) 158 else sourceSpec(id)?.third ?: 158

    fun fitH3Frames(width: Int, height: Int, want: Int, maxTokens: Long = H3_MAX_TOKENS): Int =
        if (want <= 0) 158 else H3_FRAMES.minByOrNull { kotlin.math.abs(it - want) } ?: 158

    fun needsInitImage(id: String?): Boolean = false

    /** 可复用为「关键帧动画」的本地生图模型（在生图页下载）。 */
    val localModels: List<ImageModel> = listOf(ImageCatalog.Z_IMAGE_NPU, ImageCatalog.SD15_QNN)

    /** 兼容旧调用：当前可写的视频模型目录（公共 `Download/IRIDIS/models/videogen` 优先，私有兜底）。 */
    fun videoDir(context: Context): File = VideoStorage.location(context).dir.apply { mkdirs() }

    fun isVideoDownloaded(context: Context, m: ImageModel): Boolean =
        VideoStorage.rootForModel(context, m) != null

    fun downloadedVideo(context: Context): Set<String> =
        sourceModels.filter { isVideoDownloaded(context, it) }.map { it.id }.toSet()
}
