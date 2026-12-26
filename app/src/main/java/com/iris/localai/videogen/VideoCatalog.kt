package com.iris.localai.videogen

import android.content.Context
import com.iris.localai.imagegen.Backend
import com.iris.localai.imagegen.DeviceProbe
import com.iris.localai.imagegen.ImageCatalog
import com.iris.localai.imagegen.ImageModel
import com.iris.localai.imagegen.RemoteFile
import com.iris.localai.imagegen.Tier
import java.io.File

/**
 * 3.7.119 AI 视频页模型目录：
 * - 已删除 3.7.15 内置的 LTX-Video 2B（用户反馈效果太差，连同 LtxNpu/QNN 运行库一起移除）；
 * - 下载源改为 Nightmare（AbrahamPaulJ/nightmare-mobile）的 4 个骁龙 NPU 视频模型：
 *   Wan 2.2 Turbo 5B、MiniMax H3（带声音）、Neodragon（NPU）、Wan 2.2 14B（I2V）。
 *   文件清单与大小对齐 Nightmare 的 ModelCatalog / VideoInstaller，复用生图下载器的断点续传、
 *   Hugging Face 国内镜像换源与删除逻辑。
 *   3.7.120：Wan 2.2 Turbo 5B 与 Wan 2.2 14B（I2V）通过包内 libstable-diffusion.so 的视频 C API
 *   在 IRIDIS 内直接生成 MP4。
 *   3.7.122：MiniMax H3（带声音）接入 Nightmare 的 libdit_engine.so（ABI 111，FastH3 + ClipProj），
 *   在 IRIDIS 内生成带人声/音效/音乐的 MP4；仅 Neodragon（Nightmare QNN 多图流水线）仍只提供下载。
 * - 保留已下载本地生图模型（Z-Image Turbo / SD1.5 NPU）做简单关键帧动画。
 */
object VideoCatalog {
    private fun hf(repo: String, file: String) = "https://huggingface.co/$repo/resolve/main/$file"

    private const val NIGHTMARE_DIT = "AbrahamPJ/nightmare-dit-engine"
    private val NIGHTMARE_UMT5 = RemoteFile(
        hf("city96/umt5-xxl-encoder-gguf", "umt5-xxl-encoder-Q4_K_M.gguf"), 3_655_145_312L,
        "_shared/nightmare/umt5.gguf",
    )

    /** Wan 2.2 Turbo 5B（TI2V，4 步蒸馏，GGUF；8 Elite 约 2 分 45 秒 / 832×480 5 秒）。 */
    val WAN22_TURBO_5B = ImageModel(
        id = "wan22-turbo-5b", tier = Tier.HIGH, name = "Wan 2.2 Turbo 5B", backend = Backend.SDCPP,
        files = listOf(
            RemoteFile(
                hf("hum-ma/Wan2.2-TI2V-5B-Turbo-GGUF", "Wan2_2-TI2V-5B-Turbo-Q4_0.gguf"), 3_033_897_696L,
                "wan22-turbo-5b/dit.gguf",
            ),
            NIGHTMARE_UMT5,
            RemoteFile(hf(NIGHTMARE_DIT, "taehv/taew2_2.safetensors"), 22_848_048L, "_shared/nightmare/taew2_2.safetensors"),
        ),
        fixedSize = null, defaultSteps = 4, defaultCfg = 1f,
        note = "Nightmare 源 · 6.71 GB · 704p 5 秒 · 可直接生成",
    )

    /** MiniMax H3（FastH3 4 步 GGUF，带音频；约 17.53 GB）。 */
    val MINIMAX_H3_FAST = ImageModel(
        id = "minimax-h3-fast", tier = Tier.HIGH, name = "MiniMax H3（带声音）", backend = Backend.SDCPP,
        files = listOf(
            RemoteFile(
                hf("AbrahamPJ/fasth3-dense-v1-q4_0-gguf", "fasth3_dense_v1_euler4_q4_0.gguf"), 11_583_540_608L,
                "minimax-h3-fast/dit.gguf",
            ),
            RemoteFile(
                hf("ZawShiShawn/Gestura-MiniMax-H3-VAE-GGUF", "split/vae/minimax_h3_video_vae_Q8_0.gguf"), 2_936_962_688L,
                "minimax-h3-fast/vae.gguf",
            ),
            RemoteFile(
                hf("Comfy-Org/MiniMax-H3", "vae/minimax_h3_audio_vae_fp32.safetensors"), 605_254_808L,
                "minimax-h3-fast/audio_vae.safetensors",
            ),
            RemoteFile(
                hf("NicoLab28/ClipProj-MiniMax-H3", "mmh3-4b-ClipProj-v3.1.safetensors"), 26_256_128L,
                "minimax-h3-fast/clipproj.safetensors",
            ),
            RemoteFile(
                hf("bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF", "Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf"), 2_375_774_112L,
                "minimax-h3-fast/llm.gguf",
            ),
        ),
        fixedSize = null, defaultSteps = 4, defaultCfg = 1f,
        note = "Nightmare 源 · 17.53 GB · 832×480 3 秒 73 帧 · 带声音 · 可直接生成",
        licenseNote = "限非美/英/韩/欧盟地区使用",
        licenseUrl = "https://huggingface.co/MiniMaxAI/MiniMax-H3/blob/main/LICENSE",
    )

    /** Neodragon（官方 QNN v79 包：13 个 context graph + 8 个 host asset；约 8.60 GB）。 */
    val NEODRAGON_V79 = ImageModel(
        id = "neodragon-v79", tier = Tier.HIGH, name = "Neodragon（NPU）", backend = Backend.SDCPP,
        files = listOf(
            "cliplp" to 249_451_112L, "clipg" to 1_402_277_416L, "distilt5f" to 260_050_504L,
            "ctxadaptfp16" to 260_531_784L, "vaeenc" to 41_667_768L, "mmdit_s0fs" to 1_525_163_128L,
            "mmdit_s1fs" to 1_533_523_064L, "mmdit_s2fs" to 1_573_344_888L, "vaedecsn" to 12_104_632L,
            "quicksrm2x" to 377_880L, "clipl" to 233_993_824L, "ssd1bunet" to 1_358_184_480L,
            "ssd1bvaedec" to 85_467_216L,
        ).map { (name, size) ->
            RemoteFile(
                hf("AbrahamPJ/neodragon-npu-s25u", "${name}_v79.bin"), size,
                "neodragon-v79/$name" + "_v79.bin",
            )
        } + listOf(
            "pipeline_config.json" to 565L, "video_structure.json" to 12_972L,
            "video_structure.ndw" to 4_402_736L, "mmdit_temb.ndw" to 33_055_080L,
            "ssd1b_addembed.ndw" to 20_981_936L, "clip_vocab.json" to 1_059_962L,
            "clip_merges.txt" to 524_619L, "t5_unigram.tsv" to 649_836L,
        ).map { (name, size) ->
            RemoteFile(
                hf("AbrahamPJ/neodragon-npu-s25u", "assets/$name"), size,
                "neodragon-v79/assets/$name",
            )
        },
        fixedSize = null, defaultSteps = 4, defaultCfg = 1f,
        note = "Nightmare 源 · 8.60 GB · 2 秒 49 帧 · 仅下载",
    )

    /** Wan 2.2 14B（I2V 4 步蒸馏 GGUF，高低噪双模型；约 20.81 GB，需 12 GB 级内存）。 */
    val WAN22_14B_I2V = ImageModel(
        id = "wan22-14b-i2v", tier = Tier.HIGH, name = "Wan 2.2 14B（I2V）", backend = Backend.SDCPP,
        files = listOf(
            RemoteFile(
                hf("jayn7/WAN2.2-I2V_A14B-DISTILL-LIGHTX2V-4STEP-GGUF", "low_noise/wan2.2_i2v_A14b_low_noise_lightx2v_4step-Q4_0.gguf"),
                8_567_937_664L, "wan22-14b-i2v/dit.gguf",
            ),
            RemoteFile(
                hf("jayn7/WAN2.2-I2V_A14B-DISTILL-LIGHTX2V-4STEP-GGUF", "high_noise_1030/wan2.2_i2v_A14b_high_noise_lightx2v_4step_1030-Q4_0.gguf"),
                8_567_937_664L, "wan22-14b-i2v/dit_high.gguf",
            ),
            NIGHTMARE_UMT5,
            RemoteFile(hf(NIGHTMARE_DIT, "taehv/taew2_1.safetensors"), 22_642_902L, "_shared/nightmare/taew2_1.safetensors"),
        ),
        fixedSize = null, defaultSteps = 4, defaultCfg = 1f,
        note = "Nightmare 源 · 20.81 GB · 图生视频 · 可直接生成",
    )

    /** Nightmare 模型源：可下载到 videogen 目录；Wan 5B/14B 与 MiniMax H3 可直接在 IRIDIS 内生成。 */
    val sourceModels: List<ImageModel> = listOf(WAN22_TURBO_5B, MINIMAX_H3_FAST, NEODRAGON_V79, WAN22_14B_I2V)

    /** 3.7.120/3.7.122：IRIDIS 内置视频引擎能直接推理的模型（Wan 走 libstable-diffusion.so，H3 走 libdit_engine.so）。 */
    val directModels: Set<String> = setOf(WAN22_TURBO_5B.id, WAN22_14B_I2V.id, MINIMAX_H3_FAST.id)

    fun canRunInApp(id: String?): Boolean = id != null && id in directModels

    fun isSourceOnly(id: String?): Boolean = id != null && sourceModels.any { it.id == id }

    /** 属于 Nightmare 模型源但 IRIDIS 只能下载、不能直接运行（当前仅 Neodragon）。 */
    fun isNightmareOnly(id: String?): Boolean = isSourceOnly(id) && !canRunInApp(id)

    /** Nightmare 模型源默认画幅/帧数（用于界面展示与模型默认值）。 */
    fun sourceSpec(id: String?): Triple<Int, Int, Int>? = when (id) {
        WAN22_TURBO_5B.id -> Triple(832, 480, 121)
        MINIMAX_H3_FAST.id -> Triple(832, 480, 73)
        NEODRAGON_V79.id -> Triple(1024, 640, 49)
        WAN22_14B_I2V.id -> Triple(480, 832, 33)
        else -> null
    }

    /** 直接生成模型的帧率（Wan 5B / MiniMax H3=24fps，Wan 14B I2V=16fps）。 */
    fun directFps(id: String?): Int = if (id == WAN22_14B_I2V.id) 16 else 24

    /** 直接生成模型的时长上限（秒，Wan 用整秒；H3 用下面的帧数选项）。 */
    fun directMaxSeconds(id: String?): Int = when (id) {
        WAN22_14B_I2V.id -> 3
        MINIMAX_H3_FAST.id -> 5
        else -> 5
    }

    /** MiniMax H3 的 17k+5 帧网格（0.9s 22 / 1.6s 39 / 2.3s 56 / 3.0s 73 / 3.8s 90 / 4.5s 107 / 5.2s 124）。 */
    val H3_FRAMES: List<Int> = listOf(22, 39, 56, 73, 90, 107, 124)
    /** 8 Elite 级 HTP v79 的实测 token 上限（832×480 3.0s = 8,580 可跑；3.8s 超限）。 */
    const val H3_MAX_TOKENS: Long = 8_800L
    /** HTP v75–v78（8 Gen 3）的实测 token 上限（832×480 3.0s 8,580 会失败；2.3s 6,630 可跑）。 */
    const val H3_LOW_ARCH_MAX_TOKENS: Long = 7_100L

    /** 当前设备的 H3 token 上限：HTP v79+ 用 8,800，v75–v78 用 7,100。 */
    fun h3MaxTokens(): Long {
        val arch = runCatching { DeviceProbe.htpArch(DeviceProbe.socModel()) }.getOrNull()
        return if (arch != null && arch in 1..78) H3_LOW_ARCH_MAX_TOKENS else H3_MAX_TOKENS
    }

    /** H3 的 latent 帧数：5 帧首段 2 个 latent，之后每个 17 帧 latent 步加 5。 */
    fun h3LatentFrames(frames: Int): Int = 5 * ((frames - 5) / 17) + 2

    /**
     * H3 在当前画幅下能放的帧数选项（17k+5 网格，token 数 (w/32)*(h/32)*latentFrames <= 8800）。
     * 832×480 可选 0.9/1.6/2.3/3.0 秒；384×384 可选到 5.2 秒；其他常见画幅最多 3.0 秒。
     */
    fun directFramesOptions(id: String?, width: Int, height: Int, maxTokens: Long = h3MaxTokens()): List<Int> {
        if (id != MINIMAX_H3_FAST.id) return emptyList()
        if (width <= 0 || height <= 0 || width % 32 != 0 || height % 32 != 0) return emptyList()
        val area = (width / 32).toLong() * (height / 32).toLong()
        return H3_FRAMES.filter { area * h3LatentFrames(it) <= maxTokens }
    }

    /** 切换模型或画幅时的默认帧数：H3 优先 3.0 秒（73 帧），放不下则取能放下的最长档。 */
    fun defaultFrames(id: String?, width: Int, height: Int, maxTokens: Long = h3MaxTokens()): Int {
        if (id == MINIMAX_H3_FAST.id) {
            val opts = directFramesOptions(id, width, height, maxTokens)
            return opts.lastOrNull { it <= 73 } ?: opts.firstOrNull() ?: 73
        }
        return sourceSpec(id)?.third ?: 72
    }

    /** 某个画幅下 H3 帧数的最近可选项（用于改分辨率/时长时夹取）。 */
    fun fitH3Frames(width: Int, height: Int, want: Int, maxTokens: Long = h3MaxTokens()): Int {
        val opts = directFramesOptions(MINIMAX_H3_FAST.id, width, height, maxTokens)
        if (opts.isEmpty()) return want
        if (want in opts) return want
        return opts.minByOrNull { kotlin.math.abs(it - want) } ?: opts.last()
    }

    /** 直接生成模型是否必须提供首帧图片（Wan 14B I2V）。 */
    fun needsInitImage(id: String?): Boolean = id == WAN22_14B_I2V.id

    /** 可复用为「关键帧动画」引擎的本地生图模型（在生图页下载）。 */
    val localModels: List<ImageModel> = listOf(ImageCatalog.Z_IMAGE_NPU, ImageCatalog.SD15_QNN)

    /** 兼容旧调用：当前可写的视频模型目录（公共 `Download/IRIDIS/models/videogen` 优先，私有兜底）。 */
    fun videoDir(context: Context): File = VideoStorage.location(context).dir.apply { mkdirs() }

    fun isVideoDownloaded(context: Context, m: ImageModel): Boolean =
        VideoStorage.rootForModel(context, m) != null

    fun downloadedVideo(context: Context): Set<String> =
        sourceModels.filter { isVideoDownloaded(context, it) }.map { it.id }.toSet()

    fun all(): List<ImageModel> = sourceModels + localModels
}