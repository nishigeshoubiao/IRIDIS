package com.iris.localai.videogen

import android.content.Context
import com.iris.localai.imagegen.Backend
import com.iris.localai.imagegen.ImageCatalog
import com.iris.localai.imagegen.ImageModel
import com.iris.localai.imagegen.RemoteFile
import com.iris.localai.imagegen.Tier
import java.io.File

/**
 * 3.7.15 AI 视频模型目录：
 * - 可直接在 App 内下载的完整 NPU 视频大模型权重（LTX-Video 2B QNN v81 的 5 秒/768×512 两套 + 配套 T5/VAE）；
 * - 本地关键帧动画可复用的已安装生图模型（Z-Image Turbo NPU / SD1.5 NPU）。
 * 列表用 ImageModel 表示，下载直接复用生图页同一套断点续传/换源逻辑（ImageGenDownloader）。
 */
object VideoCatalog {
    private fun hf(repo: String, file: String) = "https://huggingface.co/$repo/resolve/main/$file"

    private const val LTX_REPO = "timmyboy26/LTX-Video-2B-0.9.8-distilled-QNN"
    private const val T5_REPO = "calcuis/ltxv-gguf"

    /** 两个 LTX 模型共用的配套文件（下到 videogen/_shared，只下一次）。 */
    private val T5 = RemoteFile(hf(T5_REPO, "t5xxl_fp16-q4_0.gguf"), 2_896_123_072L, "_shared/t5xxl_fp16-q4_0.gguf")
    private val VAE_CPU = RemoteFile(hf(T5_REPO, "ltxv_0.9.5_vae_fp16.safetensors"), 2_493_868_876L, "_shared/ltxv_0.9.5_vae_fp16.safetensors")
    private val STUB = RemoteFile(hf(LTX_REPO, "ltxv_qnn_stub.safetensors"), 26_911_008L, "_shared/ltxv_qnn_stub.safetensors")

    /** 推荐：8 Elite Gen 5（v81）5 秒 512×320×121 帧版。 */
    val LTX_V81_5S = ImageModel(
        id = "ltx-v81-5s", tier = Tier.HIGH, name = "LTX-Video 2B（NPU · 5 秒）", backend = Backend.SDCPP,
        files = listOf(
            RemoteFile(hf(LTX_REPO, "v81/512x320x121/ltxv_chunk0.bin"), 671_199_232L, "ltx-v81-5s/ltxv_chunk0.bin"),
            RemoteFile(hf(LTX_REPO, "v81/512x320x121/ltxv_chunk1.bin"), 620_453_888L, "ltx-v81-5s/ltxv_chunk1.bin"),
            RemoteFile(hf(LTX_REPO, "v81/512x320x121/ltxv_chunk2.bin"), 620_453_888L, "ltx-v81-5s/ltxv_chunk2.bin"),
            RemoteFile(hf(LTX_REPO, "v81/512x320x121/ltxv_chunk3.bin"), 621_711_360L, "ltx-v81-5s/ltxv_chunk3.bin"),
            RemoteFile(hf(LTX_REPO, "v81/512x320x121/ltxv_vae_512x320x25.bin"), 1_165_504_512L, "ltx-v81-5s/ltxv_vae_512x320x25.bin"),
            RemoteFile(hf(LTX_REPO, "v81/512x320x121/ltxv_vae_enc_512x320.bin"), 468_058_112L, "ltx-v81-5s/ltxv_vae_enc_512x320.bin"),
            STUB, T5, VAE_CPU,
        ),
        fixedSize = null, defaultSteps = 8, defaultCfg = 1f,
        note = "v81 · 512×320 · 5 秒 121 帧 · 约 9.6 GB（含 T5/VAE） · 8e5 实测约 70 秒",
    )

    /** 768×512 / 25 帧版。 */
    val LTX_V81_768 = ImageModel(
        id = "ltx-v81-768", tier = Tier.HIGH, name = "LTX-Video 2B（NPU · 768×512）", backend = Backend.SDCPP,
        files = listOf(
            RemoteFile(hf(LTX_REPO, "v81/ltxv_chunk0.bin"), 589_058_912L, "ltx-v81-768/ltxv_chunk0.bin"),
            RemoteFile(hf(LTX_REPO, "v81/ltxv_chunk1.bin"), 545_005_472L, "ltx-v81-768/ltxv_chunk1.bin"),
            RemoteFile(hf(LTX_REPO, "v81/ltxv_chunk2.bin"), 545_009_568L, "ltx-v81-768/ltxv_chunk2.bin"),
            RemoteFile(hf(LTX_REPO, "v81/ltxv_chunk3.bin"), 547_479_880L, "ltx-v81-768/ltxv_chunk3.bin"),
            RemoteFile(hf(LTX_REPO, "v81/ltxv_vae_768x512x25.bin"), 706_019_328L, "ltx-v81-768/ltxv_vae_768x512x25.bin"),
            RemoteFile(hf(LTX_REPO, "v81/ltxv_vae_enc_768x512.bin"), 238_133_248L, "ltx-v81-768/ltxv_vae_enc_768x512.bin"),
            STUB, T5, VAE_CPU,
        ),
        fixedSize = null, defaultSteps = 8, defaultCfg = 1f,
        note = "v81 · 768×512 · 25 帧 · 约 8.6 GB（含 T5/VAE） · 8e5 约 26 秒起",
    )

    /** 可在 App 内直接下载的 NPU 视频模型。 */
    val videoModels: List<ImageModel> = listOf(LTX_V81_5S, LTX_V81_768)

    /** 可复用为「关键帧动画」引擎的本地生图模型（在生图页下载）。 */
    val localModels: List<ImageModel> = listOf(ImageCatalog.Z_IMAGE_NPU, ImageCatalog.SD15_QNN)

    /** 兼容旧调用：当前可写的视频模型目录（公共 `Download/IRIDIS/models/videogen` 优先，私有兜底）。 */
    fun videoDir(context: Context): File = VideoStorage.location(context).dir.apply { mkdirs() }

    fun isVideoDownloaded(context: Context, m: ImageModel): Boolean =
        VideoStorage.rootForModel(context, m) != null

    fun downloadedVideo(context: Context): Set<String> =
        videoModels.filter { isVideoDownloaded(context, it) }.map { it.id }.toSet()

    fun all(): List<ImageModel> = videoModels + localModels
}
