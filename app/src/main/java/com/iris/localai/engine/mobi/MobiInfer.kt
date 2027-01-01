package com.iris.localai.engine.mobi

import com.iris.localai.I18n
import com.iris.localai.R

import android.app.ActivityManager
import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.iris.localai.data.GenerationStats
import com.iris.localai.data.LocalModel
import com.iris.localai.engine.Backend
import com.iris.localai.engine.EngineException
import com.iris.localai.engine.GenEvent
import com.iris.localai.engine.InferenceEngine
import com.iris.localai.engine.LoadConfig
import com.iris.localai.engine.ModelDetails
import com.iris.localai.engine.MobiProcessExit
import com.iris.localai.engine.PromptMessage
import com.iris.localai.engine.SamplingConfig
import com.iris.localai.engine.StopReason
import com.iris.localai.engine.resources.ThermalGovernor
import com.mobiinfer.demo.LlamaEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong

/** Layout of a MobiInfer Qwen4-35B-A3B NPU bundle (same layout its official Android app uses). */
data class MobiSpec(
    val repo: String,
    val displayName: String,
    val family: String,
    val quant: String,
    val mainPath: String,
    val expertsDir: String,
    val draftPath: String? = null,
    val mmprojPath: String? = null,
    val mmprojBytes: Long = 0L,
    val downloadBytes: Long,
    val totalBytes: Long = downloadBytes,
    val imageMinTokens: Int = -1,
    val imageMaxTokens: Int = -1,
    val minicpmvVersion: Int = 0,
    val parameterCount: Long = 35_000_000_000L,
    /** 旧版 v0.5.10 K-quant：v0.5.13 官方已标弃用，仅保留本地识别/兼容，不再放进下载推荐。 */
    val legacy: Boolean = false,
) {
    val hasVision: Boolean get() = mmprojPath != null
    val officialMmprojName: String? get() = mmprojPath?.substringAfterLast('/')
}

/** Layout + metadata of a MobiInfer Hexagon NPU bundle (same catalog and layout as the official Android app v0.5.13). */
object MobiBundle {
    const val ENGINE_ID = "mobiinfer"
    // Qwen4-35B-A3B Q2_K（默认/兼容旧字段）
    const val MAIN_NAME = "qwen4-les-hexagon.gguf"
    const val EXPERTS_DIR = "experts-htp-tiled"
    const val DISPLAY_NAME = "Qwen4-35B-A3B (MobiInfer NPU)"
    const val TOTAL_BYTES = 25_504_863_028L
    const val REPO = "fengerhu1/Qwen4-35B-A3B-gguf-hexagon-q2k"
    const val MMproj_NAME = "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf"
    const val MMPROJ_FILE = "mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf"
    const val MMPROJ_BYTES = 489_748_896L
    const val DOWNLOAD_BYTES = 24_605_582_304L

    private fun spec(
        repo: String, displayName: String, family: String, quant: String,
        mainPath: String, expertsDir: String,
        downloadBytes: Long, totalBytes: Long = downloadBytes,
        draftPath: String? = null, mmprojPath: String? = null, mmprojBytes: Long = 0L,
        imageMinTokens: Int = -1, imageMaxTokens: Int = -1,
        minicpmvVersion: Int = 0, parameterCount: Long = 35_000_000_000L,
        legacy: Boolean = false,
    ) = MobiSpec(repo, displayName, family, quant, mainPath, expertsDir, draftPath, mmprojPath, mmprojBytes,
        downloadBytes, totalBytes, imageMinTokens, imageMaxTokens, minicpmvVersion, parameterCount, legacy)

    val QWEN4_Q2K = spec(REPO, DISPLAY_NAME, "Qwen4-35B-A3B", "Q2_K",
        "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", DOWNLOAD_BYTES, TOTAL_BYTES,
        "models/Qwen4-35B-A3B-Dflash2-Q4_0.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L,
        64, 1024, legacy = true)

    // v0.5.14 H-Quant 五档（纯 NPU + v36 sl96k-IQ4 DFlashSpine 投机草稿）；全部走魔搭 ModelScope 国内直连。
    val QWEN4_HQ2 = spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-iq2-nl-g16", "Qwen4-35B-A3B (HQ2, NPU)", "Qwen4-35B-A3B", "HQ2",
        "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 24277479261L, 24277479397L,
        "models/Qwen4-35B-A3B-DFlashSpine-IQ2.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024)
    val QWEN4_MIX23 = spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-iq2-iq3-mix12", "Qwen4-35B-A3B (Mix23 · HQ2+HQ3, NPU)", "Qwen4-35B-A3B", "Mix23",
        "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 25485434590L, 25485435430L,
        "models/Qwen4-35B-A3B-DFlashSpine-IQ2.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024)
    val QWEN4_HQ3 = spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-iq3-nl-g16", "Qwen4-35B-A3B (HQ3, NPU)", "Qwen4-35B-A3B", "HQ3",
        "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 28304010858L, 28304010907L,
        "models/Qwen4-35B-A3B-DFlashSpine-IQ4.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024)
    val QWEN4_HQ4 = spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-iq4-nl", "Qwen4-35B-A3B (HQ4, NPU)", "Qwen4-35B-A3B", "HQ4",
        "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 32330538313L, 32330537853L,
        "models/Qwen4-35B-A3B-DFlashSpine-IQ4.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024)
    val QWEN4_HQ5 = spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-iq5-nl-g16", "Qwen4-35B-A3B (HQ5, NPU)", "Qwen4-35B-A3B", "HQ5",
        "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 38917772641L, 38917773246L,
        "models/Qwen4-35B-A3B-DFlashSpine-IQ4.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024)

    /** 官方 MobiInfer v0.5.14 可下载目录（5 个 Qwen4 H-Quant + 3 个 Qwen3.5 + 2 个 MiniCPM5 + 2 个 MiniCPM-V + Sage + Qwen3-30B）；旧 Qwen4 K-quant 仅留兼容识别。 */
    val SPECS: List<MobiSpec> = listOf(
        QWEN4_HQ2, QWEN4_MIX23, QWEN4_HQ3, QWEN4_HQ4, QWEN4_HQ5,
        QWEN4_Q2K,
        spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-q3k-compact", "Qwen4-35B-A3B (Q3_K Compact, NPU)", "Qwen4-35B-A3B", "Q3_K",
            "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 28067808478L, 28936224386L,
            "models/Qwen4-35B-A3B-Dflash2-Q4_0.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024, legacy = true),
        spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-q4_0", "Qwen4-35B-A3B (Q4_0, NPU)", "Qwen4-35B-A3B", "Q4_0",
            "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 32345997528L, 33245277855L,
            "models/Qwen4-35B-A3B-Dflash2-Q4_0.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024, legacy = true),
        spec("fengerhu1/Qwen4-35B-A3B-gguf-hexagon-gsq-rco-q3k", "Qwen4-35B-A3B (Max IQ · GSQ-RCO, NPU)", "Qwen4-35B-A3B", "Q3_K",
            "models/qwen4-les-hexagon.gguf", "experts-htp-tiled", 28986896221L, 28986894129L,
            "models/Qwen4-35B-A3B-Dflash2-Q4_0.gguf", "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf", 489748896L, 64, 1024, legacy = true),
        spec("fengerhu1/Qwen3.5-35B-A3B-gguf-hexagon-q2k", "Qwen3.5-35B-A3B (Q2_K, NPU)", "Qwen3.5-35B-A3B", "Q2_K",
            "models/qwen35-les-hexagon.gguf", "experts-htp-tiled", 14865570559L, 14865566116L,
            "models/dspark-Qwen3.5-35B-A3B-Q4_0.gguf", "models/mmproj-Qwen3.5-35B-A3B-Q8_0.gguf", 614194656L, 1024, 1024),
        spec("fengerhu1/Qwen3.5-35B-A3B-gguf-hexagon-q3km", "Qwen3.5-35B-A3B (Q3_K_M, NPU)", "Qwen3.5-35B-A3B", "Q3_K_M",
            "models/qwen35-les-hexagon.gguf", "experts-htp-tiled", 20246762653L, 20246758210L,
            "models/dspark-Qwen3.5-35B-A3B-Q4_0.gguf", "models/mmproj-Qwen3.5-35B-A3B-Q8_0.gguf", 614194656L, 1024, 1024),
        spec("fengerhu1/Qwen3.5-35B-A3B-gguf-hexagon", "Qwen3.5-35B-A3B (Q4_K_M, NPU)", "Qwen3.5-35B-A3B", "Q4_K_M",
            "models/qwen35-les-hexagon.gguf", "experts-htp-tiled", 24873668526L, 24873673131L,
            "models/dspark-Qwen3.5-35B-A3B-Q4_0.gguf", "models/mmproj-Qwen3.5-35B-A3B-Q8_0.gguf", 614194656L, 1024, 1024),
        spec("fengerhu1/MiniCPM5-15B-A2.5B-gguf-hexagon-q3k-compact", "MiniCPM5-15B-A2.5B (Q3_K Compact, NPU)", "MiniCPM5-15B-A2.5B", "Q3_K",
            "models/minicpm5-les-hexagon.gguf", "experts-htp-tiled", 7072321777L, 7072318825L,
            "models/MiniCPM5-15B-A2.5B-DSpark-Q4_0.gguf", null, 0L, -1, -1, 0, 15_000_000_000L),
        spec("fengerhu1/MiniCPM5-15B-A2.5B-gguf-hexagon-q40", "MiniCPM5-15B-A2.5B (Q4_0, NPU)", "MiniCPM5-15B-A2.5B", "Q4_0",
            "models/minicpm5-les-hexagon.gguf", "experts-htp-tiled", 8877183199L, 8877180247L,
            "models/MiniCPM5-15B-A2.5B-DSpark-Q4_0.gguf", null, 0L, -1, -1, 0, 15_000_000_000L),
        spec("fengerhu1/MiniCPM-V-4.7-35B-A3B-gguf-hexagon-q2k", "MiniCPM-V-4.7 35B-A3B (Q2_K, NPU)", "MiniCPM-V-4.7 35B-A3B", "Q2_K",
            "dense/minicpm47-q2kdense-q1exp-30tps.gguf", "experts", 12085735626L, 12085731803L,
            "dense/dspark-MiniCPM-V-4_7-q2k-q4km.gguf", null, 0L),
        spec("fengerhu1/MiniCPM-V-4.7-35B-A3B-gguf-hexagon", "MiniCPM-V-4.7 35B-A3B (Q3, NPU)", "MiniCPM-V-4.7 35B-A3B", "Q3",
            "minicpm47-les-hexagon.gguf", "experts-htp-tiled", 19315177929L, 19315173512L,
            "dspark-MiniCPM-V-4_7-q8_0.gguf", "mmproj-MiniCPM-V-4_7-real-f16-pad4320.gguf", 1121568224L, -1, -1, 47),
        spec("fengerhu1/Sage-A1.5-gguf-hexagon", "Sage-A1.5 35B-A3B (Q4_K_M, NPU)", "Sage-A1.5 35B-A3B", "Q4_K_M",
            "models/sage-a1.5-les-hexagon.gguf", "experts-htp-tiled", 24862413174L, 24862408763L,
            "models/dspark-Sage-A1.5-Q4_0.gguf", "models/Sage-A1.5-mmproj.gguf", 899282880L, 1024, 1024),
        spec("fengerhu1/Qwen3-30B-A3B-gguf-hexagon", "Qwen3-30B-A3B (Q4_K_M, NPU)", "Qwen3-30B-A3B", "Q4_K_M",
            "models/qwen3-30b-a3b-les-hexagon.gguf", "experts-htp-tiled", 20331063446L, 20331058440L,
            null, null, 0L, -1, -1, 0, 30_000_000_000L),
    )

    /** 推荐/下载页展示的目录；legacy 旧 Qwen4 只参与本地目录识别。 */
    val CATALOG_SPECS: List<MobiSpec> = SPECS.filter { !it.legacy }

    private val BY_REPO = SPECS.associateBy { it.repo.lowercase() }
    private val BY_NAME = SPECS.associateBy { it.repo.substringAfter('/').lowercase() }

    fun specForRepo(repo: String): MobiSpec? = BY_REPO[repo.trim().lowercase()]
    fun specForName(name: String): MobiSpec? = BY_NAME[name.lowercase()]

    /** Find the bundle spec for a model folder (folder is named after the repo; otherwise match by payload layout). */
    fun specForDir(dir: File): MobiSpec? {
        specForName(dir.name)?.let { return it }
        return SPECS.firstOrNull { s ->
            File(dir, s.mainPath).isFile && File(dir, s.expertsDir).isDirectory
        } ?: QWEN4_Q2K.takeIf {
            sequenceOf(File(dir, "models/$MAIN_NAME"), File(dir, MAIN_NAME)).any { f -> f.isFile && f.length() > 0 }
        }
    }

    /** 卡片上的一行说明。 */
    fun purpose(s: MobiSpec): String = when {
        s == QWEN4_Q2K -> I18n.s(R.string.b389_mobi_purpose)
        else -> buildString {
            append(s.family); append(" 官方 Hexagon NPU "); append(s.quant); append(" 分块包，")
            append(if (s.hasVision) "带视觉投影" else "纯文本")
            if (s.draftPath != null) append(" + 草稿加速")
        }
    }

    /** Main GGUF: `<bundle>/<spec.mainPath>`, with root fallback for renamed folders. */
    fun mainFile(dir: File): File? {
        val s = specForDir(dir) ?: QWEN4_Q2K
        return sequenceOf(File(dir, s.mainPath), File(dir, s.mainPath.substringAfterLast('/')))
            .firstOrNull { it.isFile && it.length() > 0L }
    }

    fun expertsDir(dir: File): File? = File(dir, (specForDir(dir) ?: QWEN4_Q2K).expertsDir).takeIf { it.isDirectory }

    /** 官方投影名字/字节数按仓库规格校验；用户自选的其它 mmproj 只做最小体积校验，防止半截文件。 */
    fun validProjector(f: File): Boolean {
        if (!f.isFile || f.length() <= 0L) return false
        val official = SPECS.firstOrNull { it.officialMmprojName == f.name }
        return if (official != null) f.length() == official.mmprojBytes else f.length() >= 1_048_576L
    }

    fun mmprojInvalid(dir: File): Boolean {
        val s = specForDir(dir) ?: return false
        val name = s.officialMmprojName ?: return false
        val f = File(dir, s.mmprojPath!!)
        return f.isFile && f.length() != s.mmprojBytes
    }

    fun mmprojFile(dir: File): File? {
        val s = specForDir(dir) ?: return null
        val rel = s.mmprojPath ?: return null
        return File(dir, rel).takeIf { validProjector(it) }
    }

    /** 用户挂在 MobiInfer 目录里的视觉投影（models/ 或根目录，名字含 mmproj/projector）。 */
    fun mmprojChoices(dir: File): List<String> {
        val out = LinkedHashSet<String>()
        listOf(File(dir, "models"), dir).forEach { d ->
            d.listFiles()?.sortedBy { it.name }?.forEach { f ->
                val n = f.name.lowercase()
                if (validProjector(f) && n.endsWith(".gguf") && ("mmproj" in n || "projector" in n)) {
                    out += f.relativeTo(dir).path
                }
            }
        }
        return out.toList()
    }

    /** 自动选中的视觉投影（显示用相对路径）；没有则 null。 */
    fun mmprojAutoRelative(dir: File): String? =
        mmprojFile(dir)?.let { it.relativeTo(dir).path } ?: mmprojChoices(dir).firstOrNull()

    /**
     * 解析要加载的视觉投影：null = 自动（优先当前模型官方投影，其次目录里找到的第一个）；
     * [com.iris.localai.engine.llama.MmprojPairing.OFF] = 明确不挂载；其它 = 用户选的文件（相对 bundle 的路径）。
     */
    fun resolveMmproj(dir: File, pick: String?): File? {
        if (pick == com.iris.localai.engine.llama.MmprojPairing.OFF) return null
        if (pick.isNullOrBlank()) {
            return mmprojFile(dir)
                ?: mmprojChoices(dir).firstOrNull()?.let { File(dir, it) }?.takeIf { validProjector(it) }
        }
        val t = pick.trim()
        val direct = File(t)
        if (direct.isAbsolute) return direct.takeIf { validProjector(it) }
        return listOf(File(dir, t), File(dir, "models/$t"))
            .firstOrNull { validProjector(it) }
    }

    fun draftFile(dir: File): File? {
        val rel = (specForDir(dir) ?: QWEN4_Q2K).draftPath ?: return null
        val f = File(dir, rel)
        if (!f.isFile || f.length() <= 0L) return null
        // v0.5.14：草稿升级后按官方字节数校验；旧 317MB 草稿会被判定为过期并触发 downloadDraft 覆盖更新。
        val meta = DRAFT_META[rel]
        if (meta != null && f.length() != meta.bytes) return null
        return f
    }

    /** 草稿是否需要更新（文件缺失或大小与 v0.5.14 规格不符）。 */
    fun draftNeedsUpdate(dir: File): Boolean {
        val s = specForDir(dir) ?: QWEN4_Q2K
        return s.draftPath != null && draftFile(dir) == null
    }

    // 草稿文件元数据（ModelScope 国内直连）。旧 Qwen4 用 DFlash2，v0.5.14 新 H-Quant 用 v36 sl96k-IQ4 DFlashSpine（两档文件名不同、内容与 SHA 相同）。
    const val DRAFT_NAME = "models/Qwen4-35B-A3B-Dflash2-Q4_0.gguf"
    const val DRAFT_BYTES = 328_298_720L
    const val DRAFT_SHA256 = "ba43e1c6c960162b23119a2f2d05908bac73a9893eaf15af233469685d2a7fe3"
    private data class DraftMeta(val bytes: Long, val sha256: String)
    private val DRAFT_META: Map<String, DraftMeta> = mapOf(
        DRAFT_NAME to DraftMeta(DRAFT_BYTES, DRAFT_SHA256),
        // v0.5.14：五档 Qwen4 H-Quant 统一升级 v36 sl96k-IQ4 96K 中文均衡草稿（净增约 331 MB 增量更新）。
        "models/Qwen4-35B-A3B-DFlashSpine-IQ2.gguf" to DraftMeta(
            347_373_728L, "2c257e824c745217f60f652a453d5ec7073419f1b02eeecf5c45eca819919793"),
        "models/Qwen4-35B-A3B-DFlashSpine-IQ4.gguf" to DraftMeta(
            347_373_728L, "2c257e824c745217f60f652a453d5ec7073419f1b02eeecf5c45eca819919793"),
    )

    /** 任意 Qwen4 模型缺少草稿时按当前规格自动补下（旧 DFlash2 / 新 DFlashSpine，约 300MB）。 */
    fun downloadDraft(dir: File, onProgress: (Float) -> Unit = {}): Boolean {
        val spec = specForDir(dir) ?: QWEN4_Q2K
        val rel = spec.draftPath ?: return false
        val meta = DRAFT_META[rel] ?: run {
            Log.w("IrisMobiInfer", "no draft metadata for $rel; skip auto-download")
            return false
        }
        val url = "https://modelscope.cn/models/${spec.repo}/resolve/master/$rel"
        val target = File(dir, rel)
        val part = File(target.path + ".part")
        val parent = target.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        if (part.exists()) part.delete()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "IRIDIS/3.7.188")
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: meta.bytes
            var done = 0L
            var lastReport = 0L
            conn.inputStream.use { inp ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport >= (8 shl 20)) {
                            lastReport = done
                            runCatching { onProgress(0.03f + 0.12f * (done.toFloat() / total).coerceIn(0f, 1f)) }
                        }
                    }
                    out.fd.sync()
                }
            }
            if (part.length() != meta.bytes) throw IOException("size ${part.length()} != ${meta.bytes}")
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(part).use { inp ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (!sha.equals(meta.sha256, true)) throw IOException("sha256 mismatch: $sha")
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("rename failed")
            Log.i("IrisMobiInfer", "draft downloaded: ${target.absolutePath} (${target.length()} bytes)")
            return true
        } catch (t: Throwable) {
            Log.w("IrisMobiInfer", "draft download failed ($rel): ${t.message ?: t.javaClass.simpleName}")
            runCatching { part.delete() }
            return false
        } finally {
            conn?.disconnect()
        }
    }

    fun isBundle(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val s = specForDir(dir) ?: return false
        val main = mainFile(dir) ?: return false
        val experts = File(dir, s.expertsDir).takeIf { it.isDirectory } ?: return false
        return File(experts, "manifest.json").isFile && main.length() > 1L * 1024 * 1024
    }

    fun displayName(folderName: String): String = specForName(folderName)?.displayName
        ?: if (folderName.contains("qwen4", ignoreCase = true) || folderName.contains("mobi", ignoreCase = true))
            QWEN4_Q2K.displayName else folderName

    /** 仓库文件列表是不是 [spec] 的 Hexagon 分块包（主文件 + 专家 manifest + 至少一层专家）。 */
    fun isRepoFiles(spec: MobiSpec, paths: Set<String>): Boolean =
        spec.mainPath in paths &&
            "${spec.expertsDir}/manifest.json" in paths &&
            paths.any { it.startsWith("${spec.expertsDir}/layer_") && it.endsWith(".bin") }

    /** 只下载 App 真正会读的文件：主模型、专家 + manifest + conversion、草稿、官方视觉投影和 SHA256SUMS；跳过 Q8_0/f16 投影等。 */
    fun shouldDownload(spec: MobiSpec, path: String): Boolean {
        if (path == "SHA256SUMS" || path == spec.mainPath) return true
        if (spec.draftPath != null && path == spec.draftPath) return true
        if (spec.mmprojPath != null && path == spec.mmprojPath) return true
        return path.startsWith("${spec.expertsDir}/") &&
            (path.endsWith(".bin") || path.endsWith("/manifest.json") || path.endsWith("/conversion.json"))
    }
}

/**
 * 3.7.179：官方 v0.5.13 的 MoE prefill 内存保护水位（MB）。默认 16GB 机型为 1200MB，
 * 会把同步预填充硬下限抬到 944 MiB（1200-256），要求 MemAvailable >= 944+34=978 MiB；
 * IRIDIS 主进程（Compose+WebView 3D 预览）常驻后仅剩 ~824 MiB，预填充会被误拒绝。
 * 显式降到 768MB（高于官方 8GB 档 600MB），硬下限变 512 MiB，只需 512+34=546 MiB 即可继续，
 * 同时保留官方最低 512 MiB 安全余量，避免 CDSP 崩溃。
 */
internal const val MOBI_PREFILL_SHRINK_LOW_MB = 768

/**
 * Extract and load the prebuilt MobiInfer runtime. This object is only ever touched inside the
 * dedicated `:mobiinfer` process: MobiInfer ships its own libggml 与 libllama 运行库 with the same
 * SONAMEs as GenieX's runtime, so sharing a process with IRIDIS's other engines breaks their NPU
 * backend resolution. Process isolation keeps the main app's GenieX NPU path completely untouched.
 */
internal object MobiNativeHolder {
    private const val TAG = "IrisMobiInfer"
    @Volatile private var instance: LlamaEngine? = null
    /** 上次 HTP 探测进程崩溃时，这次启动自动回退 GPU/CPU（官方 v0.5.13 行为）。 */
    @Volatile var htpCrashedFallback: Boolean = false
        private set

    fun ensureInitialized(context: Context): LlamaEngine {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            // 3.7.82: 与官方 App 一致，直接从 APK 安装出来的 nativeLibraryDir 加载。
            // 之前解包到 filesDir 再用 ADSP_LIBRARY_PATH 指过去，DSP 的 adsprpcd 进程通常读不到
            // app 私有目录里的 HTP skel，HTP 会话会悄悄退回 CPU —— 这是 IRIDIS 比官方热得多的根因。
            val dir = File(context.applicationInfo.nativeLibraryDir)
            if (!File(dir, "libmobiinfer.so").isFile || !File(dir, "libmobishim.so").isFile) {
                throw java.io.IOException("MobiInfer native libs missing in ${dir.absolutePath}")
            }
            // 官方 init 会把 OpenMP 设为 0ms blocktime / PASSIVE wait；这里在加载 v86 内核之前先设好，
            // 避免 libomp 初始化时沿用默认 200ms spin。
            runCatching {
                android.system.Os.setenv("KMP_BLOCKTIME", "0", true)
                android.system.Os.setenv("OMP_WAIT_POLICY", "PASSIVE", true)
                // v0.5.12+ 官方默认关闭 OpenMP 绑核，避免异构核调度崩溃。
                android.system.Os.setenv("KMP_AFFINITY", "disabled", true)
                // 3.7.179：降低 MoE prefill 的内存安全水位，给 16GB 机型的 IRIDIS 主进程/内置网页留出空间；
                // 若用户或调试属性已显式配置则尊重原值。
                if (android.system.Os.getenv("LLAMA_MOE_CHUNK_SHRINK_LOW_MB").isNullOrBlank()) {
                    android.system.Os.setenv(
                        "LLAMA_MOE_CHUNK_SHRINK_LOW_MB",
                        MOBI_PREFILL_SHRINK_LOW_MB.toString(),
                        true,
                    )
                }
            }
            // v0.5.14：用官方 libmobi_cpu_probe 探测 ARM64 特性（原生内核探针 + 多核交集），
            // 并在加载 libmobishim/libmobiinfer 前预加载 i8mm+bf16 优化版 ggml-cpu。
            runCatching { Log.i(TAG, com.mobiinfer.demo.CpuFeatures.summary()) }
            runCatching { com.mobiinfer.demo.CpuFeatures.preloadBestGgmlCpu() }
                .onFailure { Log.w(TAG, "preload ggml-cpu failed: ${it.message}") }
            System.load(File(dir, "libmobishim.so").absolutePath)
            // v0.5.13 HTP 崩溃保护：native 在 HTP 探测前写入 pending，正常返回后改名 .done；
            // 如果上次进程在 libcdsprpc 内崩溃，本次直接跳过 HTP，回退 Vulkan GPU/CPU。
            val decision = HtpProbeLog(context.noBackupFilesDir).resolveInitDecision(isMediaTekDevice())
            htpCrashedFallback = decision.crashedFallback
            if (decision.crashedFallback) {
                Log.w(TAG, "previous HTP probe interrupted; falling back to Vulkan GPU / CPU")
            }
            val e = LlamaEngine()
            e.init(
                dir.absolutePath,
                decision.allowHtp,
                decision.probePath.takeIf { it.isNotEmpty() },
            )
            // 3.7.171: v0.5.13 官方初始化流程要求注册 filesDir/cacheDir（内存压力与 KV 回收路径会用到）。
            runCatching { com.mobiinfer.demo.nativeSetFilesDir(context.filesDir.absolutePath) }
                .onFailure { Log.w(TAG, "setFilesDir failed: ${it.message}") }
            runCatching { e.nativeSetCacheDir(context.cacheDir.absolutePath) }
                .onFailure { Log.w(TAG, "setCacheDir failed: ${it.message}") }
            runCatching {
                val snap = File(context.filesDir, "mobiinfer_kv_snapshots").apply { mkdirs() }
                e.nativeConfigureKvSnapshots(snap.absolutePath, true, 2560L * 1024L * 1024L)
            }.onFailure { Log.w(TAG, "configureKvSnapshots failed: ${it.message}") }
            instance = e
            return e
        }
    }
}

internal data class MobiGenOutcome(
    val reason: StopReason,
    val error: String?,
    val promptTokens: Int,
    val generatedTokens: Int,
    val prefillMs: Long,
    val decodeMs: Long,
    /** 3.7.189：官方 MoE 预填充内存保护的结构化字段，主进程据此释放内存并自动重试。 */
    val prefillMemory: MobiServerFirst.PrefillMemory? = null,
)

/**
 * 3.7.177：优先用主进程实测的首字→结束时长（再减去温控暂停）作为解码耗时。
 * 服务端 timings 可能已扣过暂停或未扣，直接相减会在长暂停时把分母压成 1ms，tok/s 虚高。
 */
internal fun effectiveDecodeMs(firstPieceAtMs: Long, doneAtMs: Long, decodePauseMs: Long, rawDecodeMs: Long): Long {
    if (firstPieceAtMs > 0L && doneAtMs >= firstPieceAtMs) {
        return (doneAtMs - firstPieceAtMs - decodePauseMs.coerceAtLeast(0L)).coerceAtLeast(1L)
    }
    return when {
        rawDecodeMs <= 0L -> 0L
        decodePauseMs <= 0L -> rawDecodeMs
        decodePauseMs >= rawDecodeMs -> rawDecodeMs
        else -> (rawDecodeMs - decodePauseMs).coerceAtLeast(1L)
    }
}

/**
 * 3.7.186：MobiInfer 视觉编码失败恢复策略（纯文本判定，便于 JVM 单测）。
 * 官方 server 在 mtmd 图片编码/图片 embedding 解码返回非 0 时统一回 500 failed to process image；
 * 在手机上常见于截图尺寸变化后 HTP/内存不足。先缩小图片重试，再不行就跳过图片用文字继续。
 */
internal object MobiVisionRecovery {
    fun isImageProcessFailure(error: String?): Boolean {
        val e = error?.lowercase().orEmpty()
        if (e.isEmpty()) return false
        if (e.contains("failed to process image")) return true
        if (e.contains("multimodal context is not loaded")) return true
        if (e.contains("failed to encode image") || e.contains("failed to decode image")) return true
        return e.contains("server error") && e.contains("\"code\":500") && e.contains("image")
    }

    const val visibleNotice = "（浏览器画面/图片识别失败，已自动跳过截图，改用文字方式继续）\n\n"

    const val textOnlyNote = "【系统提示：本轮附带的图片/浏览器截图无法被 MobiInfer 视觉编码器读取，已自动跳过图片。" +
        "请不要假设看到了图片内容，改用读取 HTML 源码、文本工具或其它非截图方式继续完成任务；" +
        "如确有必要看画面，请告知用户当前设备内存不足导致截图识图失败，并建议关闭后台应用或降低识图清晰度后重试。】"
}

/**
 * 3.7.235：Hexagon DSP 会话进入 fatal/fail-closed 后，同一个 :mobiinfer 进程里的 HTP 后端无法再恢复，
 * 后续请求只会继续报同样的 500 / llama_decode=-2；必须杀进程重启并重新加载模型。
 * 典型错误：`Decode preparation failed ... llama_decode=-2` +
 * `ggml-hex: extended_unmap refused ... DSP session is already fatal (fail closed)`。
 */
internal object MobiBackendFatal {
    fun isFatal(error: String?): Boolean {
        val e = error?.lowercase().orEmpty()
        if (e.isEmpty()) return false
        if (e.contains("dsp session is already fatal")) return true
        if (e.contains("ggml-hex") && (e.contains("fail closed") || e.contains("extended_unmap refused"))) return true
        return e.contains("decode preparation failed") && e.contains("llama_decode=-2")
    }

    /** 复用 MobiProcessExit 前缀，让 EngineManager 自动触发重新加载；不要把原始 JSON 抛给用户。 */
    val userMessage: String = MobiProcessExit.PREFIX + "：NPU 推理后端异常（DSP 会话已失效），正在自动重新加载模型，请稍后重试本轮。"
}

/**
 * Native MobiInfer runtime wrapper. Runs only on the `:mobiinfer` service worker thread (except
 * [cancel], which just raises the native atomic cancel flag).
 */
internal class MobiCore(private val context: Context) {
    private data class Turn(val role: String, val content: String)

    companion object {
        private const val ANSWER_MARKER = "<<<IRIS_FINAL>>>"
        private const val MARKER_RULE = "[必须遵守的输出格式] 思考完成后、开始写最终回答或工具调用之前，必须另起一行只输出标记 <<<IRIS_FINAL>>>（不含引号），然后从下一行开始写最终回答或工具调用。该标记只能出现一次，思考过程中不要提到它。思考尽量简短，不要超过 300 字。"
    }

    @Volatile private var loaded = false
    @Volatile private var cancelled = false
    @Volatile private var contextSize = 262_144
    @Volatile private var engine: LlamaEngine? = null
    @Volatile private var activeHttp: HttpURLConnection? = null
    @Volatile private var apiPort = 0
    @Volatile private var apiToken = ""
    @Volatile private var serverSystemInstalled = false
    private var trackedSystem: String? = null
    private var trackedTurns: List<Turn> = emptyList()
    private var hasTrackedState = false
    fun load(modelPath: String, requestedCtx: Int, mmprojPath: String? = null, uncensored: Boolean = false, onProgress: (Float) -> Unit): ModelDetails {
        val dir = File(modelPath)
        val spec = MobiBundle.specForDir(dir) ?: MobiBundle.QWEN4_Q2K
        val main = MobiBundle.mainFile(dir)
            ?: throw EngineException("MobiInfer 模型缺少主文件：${spec.mainPath}")
        val experts = MobiBundle.expertsDir(dir)
            ?: throw EngineException("MobiInfer 模型缺少专家目录：${spec.expertsDir}")
        if (!File(experts, "manifest.json").isFile) {
            throw EngineException("MobiInfer 专家目录缺少 manifest.json，请重新下载完整的 NPU 分块包")
        }
        // 3.7.88：恢复用户可选上下文，范围 2K–256K（262,144）；默认由上层给 256K，手动选择后按选择加载。
        // native 还会按机型 RAM 再封顶（>=11GB 设备上限 262144，低内存设备 131072）。
        val ctx = requestedCtx.coerceIn(2_048, 262_144)
        val draftExpected = spec.draftPath != null
        var draftOk = !draftExpected || MobiBundle.draftFile(dir) != null
        if (draftExpected && !draftOk) {
            Log.i("IrisMobiInfer", "draft missing: ${spec.draftPath}; downloading from ModelScope")
            draftOk = MobiBundle.downloadDraft(dir, onProgress)
        }
        val mi = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mi)
        // 系统预留（≥3072 MB 或总内存 20%）之外，再给 IRIDIS 主进程（Compose + WebView 实测约 2.0 GB）
        // 留出 2048 + 768 MB，并把专家缓存上限压到 11.2 GB：否则 16 GB 机型的官方预算会把可用内存挤到
        // 只剩 540 MiB，差 6 MiB 过不了官方 512 + 34 的预填充安全线（3.7.192 起多留 256 MB 余量）。
        val totalMb = (mi.totalMem / 1_000_000L).toInt().takeIf { it > 0 } ?: 16_000
        val reserve = maxOf(3072, totalMb / 5)
        val hostReserve = 2_048 + 768
        val usable = ((totalMb - reserve - hostReserve) / 100) * 100
        val budgetMb = usable.coerceIn(3_800, 11_200)

        onProgress(0.03f)
        val e = try {
            MobiNativeHolder.ensureInitialized(context)
        } catch (t: Throwable) {
            throw EngineException("无法加载 MobiInfer 原生引擎：${t.message ?: t.javaClass.simpleName}", t)
        }
        engine = e
        cancelled = false
        loaded = false
        hasTrackedState = false
        trackedTurns = emptyList()
        onProgress(0.15f)
        e.setElasticResizeEnabledNative(true)
        runCatching { e.setImageTokenLimitsNative(spec.imageMinTokens, spec.imageMaxTokens) }
        // MobiInfer 官方默认关闭思考（getEnableThinking 默认 false）；思考模式仅在用户手动打开时启用，
        // 启用后由 MobiCore.generate() 用显式分隔标记把思考/正文切开（详见那里的 ANSWER_MARKER）。
        e.setEnableThinkingNative(false)
        e.setSamplingTemperatureNative(0.6f)
        // 3.7.205：MobiInfer 0.5.16.1 无限制模式（residual projection adapter），必须在 e.load() 之前设置。
        val residual = MobiResidual.syncBeforeLoad(context, e, spec.family, uncensored) { p -> onProgress(0.04f + 0.10f * p.coerceIn(0f, 1f)) }
        val residualDesc = when (residual) {
            is MobiResidual.Outcome.Applied -> " · 无限制模式"
            is MobiResidual.Outcome.Unsupported -> if (uncensored) " · 无限制模式未启用（当前模型不支持）" else ""
            is MobiResidual.Outcome.Failed -> " · 无限制模式未启用：${residual.reason.take(60)}"
            MobiResidual.Outcome.Disabled -> ""
        }
        if (residual is MobiResidual.Outcome.Applied) Log.i("IrisMobiInfer", "residual adapter active family=${spec.family}")
        else if (residual is MobiResidual.Outcome.Failed) Log.w("IrisMobiInfer", "residual adapter failed: ${residual.reason}")
        e.onPrefillProgress = { processed, total, _, _ ->
            if (total > 0) runCatching { onProgress(0.15f + 0.35f * (processed.toFloat() / total).coerceIn(0f, 1f)) }
        }
        var visionOk = false
        var visionFail = ""
        try {
            val rc = e.load(main.absolutePath, experts.absolutePath, budgetMb, ctx)
            if (rc != 0) throw EngineException("MobiInfer 加载模型失败（$rc）：${e.lastErrorNative().orEmpty().trim()}")
            onProgress(0.50f)
            // 3.7.89：视觉投影（Qwen4 多模态）。官方流程是 load 之后、prepare 之前 loadMmproj(path, 9)；
            // 3.7.91：由上层按模型的 mmproj 选择传入；3.7.93：传 null 时兜底自动找 pad4320，传 "off" 表示明确不挂载。
            val picked = when {
                mmprojPath == "off" -> null
                mmprojPath.isNullOrBlank() -> MobiBundle.resolveMmproj(dir, null)?.absolutePath
                else -> mmprojPath
            }
            val mmproj = picked?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { MobiBundle.validProjector(it) }
            Log.i("IrisMobiInfer", "mmproj pick=${mmprojPath ?: "auto"} resolved=${mmproj?.absolutePath ?: "none"}")
            if (mmproj != null) {
                val mrc = runCatching { e.loadMmproj(mmproj.absolutePath, 9) }.getOrDefault(-1)
                visionOk = mrc == 0
                if (visionOk) {
                    // 对齐官方 LlamaEngine：loadMmproj 成功后把视觉家族版本告知 native（MiniCPM-V 4.7 = 47，其它 = 0）。
                    runCatching { e.setMinicpmvVersionNative(spec.minicpmvVersion) }
                    Log.i("IrisMobiInfer", "mmproj loaded: ${mmproj.name} (${mmproj.length() / 1_000_000} MB)")
                } else {
                    val err = e.lastErrorNative().orEmpty().trim()
                    visionFail = " · 视觉投影加载失败($mrc)"
                    Log.w("IrisMobiInfer", "loadMmproj failed rc=$mrc: $err")
                }
            } else {
                if (picked?.isNotBlank() == true) visionFail = " · 视觉投影文件不完整"
                Log.w("IrisMobiInfer", "mmproj not attached (text-only)")
            }
            onProgress(0.55f)
            val prep = e.prepare()
            if (prep != 0) throw EngineException("MobiInfer 启动 NPU 推理失败（$prep）：${e.lastErrorNative().orEmpty().trim()}")
        } catch (t: Throwable) {
            runCatching { e.unload() }
            engine = null
            throw if (t is EngineException) t else EngineException("MobiInfer 加载失败：${t.message ?: t.javaClass.simpleName}", t)
        }
        loaded = true
        contextSize = ctx
        serverSystemInstalled = false
        apiPort = 0
        apiToken = ""
        // 3.7.82: 官方默认的 server-first 路径 —— 在 :mobiinfer 进程里起一个仅 loopback 的
        // OpenAI HTTP server（ephemeral port），Qwen4 NPU MoE 聊天走 /v1/chat/completions，
        // 由 server_context 做 chat template 和最长公共前缀 KV 复用。
        runCatching {
            val tok = e.localApiInternalTokenNative().orEmpty()
            val p = e.rebindLocalApiNative("127.0.0.1", 0, tok)
            if (p > 0) {
                apiPort = p
                apiToken = tok
                Log.i("IrisMobiInfer", "server-first loopback ready on 127.0.0.1:$p")
            } else {
                Log.w("IrisMobiInfer", "server-first loopback unavailable (rc=$p); legacy JNI only")
            }
        }.onFailure { Log.w("IrisMobiInfer", "server-first start failed: ${it.message}") }
        val code = runCatching { e.nativeGetActiveBackend() }.getOrNull().orEmpty().trim()
        val actualBackend = when (code.uppercase()) {
            "NPU_HEXAGON" -> Backend.NPU
            "GPU_VULKAN" -> Backend.GPU
            else -> Backend.CPU
        }
        val desc = runCatching { e.nativeGetBackendDescription() }.getOrNull().orEmpty().trim()
        val htpFallback = MobiNativeHolder.htpCrashedFallback
        val backendText = "MobiInfer v0.5.16.1" +
            (if (desc.isNotEmpty()) " · $desc" else if (code.isNotEmpty()) " · $code" else "") +
            (if (htpFallback) " · HTP已回退" else "") + residualDesc
        if (htpFallback) Log.w("IrisMobiInfer", "HTP crash-guard fallback active; backendCode=$code")
        if (draftExpected && !draftOk) Log.w("IrisMobiInfer", "draft not found: ${spec.draftPath}（decode 会明显变慢）")
        Log.i("IrisMobiInfer", "loaded ${main.name} ctx=$ctx budget=${budgetMb}MB elastic=true backendCode=$code desc=$desc")
        onProgress(1f)
        return ModelDetails(
            description = "${spec.family} · MobiInfer Hexagon NPU" + (if (!draftExpected || draftOk) "" else " · 未找到草稿") + visionFail + residualDesc + (if (htpFallback) " · 上次HTP探测中断，已回退" else ""),
            parameterCount = spec.parameterCount,
            contextLength = ctx,
            trainContextLength = 262_144,
            supportsThinking = true,
            supportsVision = visionOk,
            supportsAudio = false,
            hasChatTemplate = true,
            backend = backendText,
            activeBackend = actualBackend,
        )
    }

    /** 原样把已有图片文件转成 data URI（保持第一轮识图行为不变）。 */
    private fun rawImageUri(path: String): String? = runCatching {
        val f = File(path)
        if (!f.isFile || f.length() <= 0L) return@runCatching null
        val lower = path.lowercase()
        val mime = when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            else -> "image/jpeg"
        }
        "data:$mime;base64," + android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
    }.getOrNull()

    /**
     * 3.7.186：把图片重新压成指定长边的小 JPEG，用于视觉编码失败后的降级重试。
     * 不依赖原始格式/方向（解码后的像素直接重新编码），保证送给 mtmd 的是合法基线 JPEG。
     */
    private fun scaledJpegUri(path: String, maxSide: Int, quality: Int = 82): String? = runCatching {
        val src = File(path)
        if (!src.isFile || src.length() <= 0L) return@runCatching null
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(path, bounds)
        val ow = bounds.outWidth
        val oh = bounds.outHeight
        if (ow <= 0 || oh <= 0) return@runCatching null
        val scale = if (maxOf(ow, oh) > maxSide) maxSide.toFloat() / maxOf(ow, oh) else 1f
        val tw = maxOf(1, Math.round(ow * scale).toInt())
        val th = maxOf(1, Math.round(oh * scale).toInt())
        var sample = 1
        while (ow / (sample * 2) >= tw && oh / (sample * 2) >= th) sample *= 2
        val decoded = android.graphics.BitmapFactory.decodeFile(
            path,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return@runCatching null
        val scaled = if (decoded.width == tw && decoded.height == th) decoded
            else android.graphics.Bitmap.createScaledBitmap(decoded, tw, th, true)
        // 透明图拍平到白底，避免 JPEG 把透明区域变黑。
        val out = if (!scaled.hasAlpha()) scaled else android.graphics.Bitmap.createBitmap(
            scaled.width, scaled.height, android.graphics.Bitmap.Config.ARGB_8888,
        ).also { flat ->
            android.graphics.Canvas(flat).apply {
                drawColor(android.graphics.Color.WHITE)
                drawBitmap(scaled, 0f, 0f, null)
            }
        }
        val bytes = java.io.ByteArrayOutputStream()
        val ok = out.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), bytes)
        val data = if (ok) bytes.toByteArray() else ByteArray(0)
        listOf(out, scaled, decoded).distinct().forEach { runCatching { it.recycle() } }
        if (data.isEmpty()) return@runCatching null
        Log.i("IrisMobiInfer", "vision retry image ${src.name}: ${ow}x${oh} -> ${tw}x${th}, ${data.size} bytes, q=$quality")
        "data:image/jpeg;base64," + android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP)
    }.getOrNull()

    fun generate(
        system: String,
        priorRoles: List<String>,
        priorTexts: List<String>,
        current: String,
        maxNew: Int,
        temperature: Float,
        disableThinking: Boolean,
        currentImages: List<String> = emptyList(),
        emit: (String) -> Unit,
    ): MobiGenOutcome {
        val e = engine
        if (!loaded || e == null) return MobiGenOutcome(StopReason.ERROR, "MobiInfer 模型尚未加载", 0, 0, 0, 0)
        cancelled = false
        val thinkingOn = !disableThinking
        // Qwen4 模板预开 <think>。3.7.84：思考模式也改走官方 server-first——/v1/chat/completions
        // 会按 enable_thinking 输出 reasoning_content + content 两个通道，并复用 llama-server 的
        // KV 前缀；之前只有「思考关」走 server-first，思考时退回 legacy JNI + 分隔标记，
        // 模型一旦不按 <<<IRIS_FINAL>>> 输出，正文就被整段折进思考块，AgentLoop 还会误判空回答再问一轮。
        val legacySystem = if (thinkingOn) {
            (if (system.isNotEmpty()) system + "\n\n" else "") + MARKER_RULE
        } else system
        val prior = priorRoles.indices.map { Turn(priorRoles[it], priorTexts.getOrElse(it) { "" }) }
            .filter { it.role == "user" || it.role == "assistant" }
        val activeTurns = prior + Turn("user", current)
        // 3.7.82: 不要再往本轮 user 文本里塞 NowTime / GenUI 这类每轮都变的后缀 ——
        // 聊天历史里存的是原始 user 文本，只要带了易变后缀，下一轮拼出的 prompt 在上一个
        // user 位置就 prefix miss，server_context / legacy KV 都只能重新 prefill。
        // 官方 App 的用户消息就是纯文本；时间类工具自己取时间即可。
        val effectiveCurrent = current
        val started = System.currentTimeMillis()
        // 当前 user 附带的图片转 base64 data URI（withImages 已缩放为长边 <=1024 的 JPEG）。
        val imageUris = currentImages.mapNotNull { rawImageUri(it) }
        if (imageUris.isNotEmpty()) Log.i("IrisMobiInfer", "multimodal turn: images=${imageUris.size} chars=${imageUris.sumOf { it.length }}")
        if (apiPort > 0) {
            fun buildMsgs(uris: List<String>, extraNote: String = ""): ArrayList<MobiServerFirst.Msg> {
                val out = ArrayList<MobiServerFirst.Msg>(prior.size + 2)
                if (system.isNotEmpty()) out.add(MobiServerFirst.Msg("system", system))
                for (t in prior) if (t.content.isNotEmpty()) out.add(MobiServerFirst.Msg(t.role, t.content))
                val text = if (extraNote.isEmpty()) effectiveCurrent else effectiveCurrent + "\n\n" + extraNote
                out.add(MobiServerFirst.Msg("user", text, uris))
                return out
            }
            var activeImageUris = imageUris
            var msgs = buildMsgs(activeImageUris)
            // Native 的 impl->thinking 会被 patch_chat_completions_body 用来覆盖请求里的
            // enable_thinking；思考开/关都必须同步到 native 标志。
            runCatching { e.setEnableThinkingNative(thinkingOn) }
            if (!serverSystemInstalled) {
                if (system.isNotEmpty()) runCatching { e.processSystemPrompt(system) }
                serverSystemInstalled = true
            }
            Log.i("IrisMobiInfer", "server-first turn: msgs=${msgs.size} images=${activeImageUris.size} maxNew=$maxNew temp=$temperature thinking=$thinkingOn")
            // 3.7.186：视觉编码失败（500 failed to process image）恢复状态：
            // 0=原始图；1=已降级到 320px 重试；2=已改纯文本继续。避免因一次视觉编码失败整轮任务中断。
            var visionRecovery = 0
            var textOnlyNoticeEmitted = false
            while (true) {
                val sf = MobiServerFirst.stream(
                    port = apiPort,
                    token = apiToken,
                    modelId = "mobiinfer",
                    messages = msgs,
                    maxNew = maxNew,
                    temperature = temperature,
                    enableThinking = thinkingOn,
                    register = { activeHttp = it },
                    isCancelled = { cancelled },
                    emit = emit,
                )
                if (sf.ok) {
                    hasTrackedState = false
                    Log.i("IrisMobiInfer", "server-first done reason=${sf.reason} thinking=$thinkingOn promptTok=${sf.promptTokens} prefillMs=${sf.promptMs} decodeTok=${sf.generatedTokens} decodeMs=${sf.decodeMs} cacheN=${sf.cacheN} draftN=${sf.draftN} accepted=${sf.draftAccepted} visionRecovery=$visionRecovery")
                    return MobiGenOutcome(sf.reason, null, sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs)
                }
                if (sf.reason == StopReason.CANCELLED || cancelled) {
                    hasTrackedState = false
                    return MobiGenOutcome(StopReason.CANCELLED, null, sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs)
                }
                if (MobiBackendFatal.isFatal(sf.error)) {
                    hasTrackedState = false
                    Log.w("IrisMobiInfer", "server-first fatal DSP backend error: ${sf.error}")
                    return MobiGenOutcome(StopReason.ERROR, sf.error, sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs)
                }
                if (!sf.beforeFirstPiece) {
                    hasTrackedState = false
                    Log.w("IrisMobiInfer", "server-first failed mid-stream: ${sf.error}")
                    return MobiGenOutcome(StopReason.ERROR, sf.error, sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs)
                }
                // 3.7.175/3.7.189：Shared MoE prefill 内存保护是可恢复错误（官方保持模型加载、只拒当前请求）。
                // 不再只在服务进程里空等：把结构化字段回传主进程，由主进程清缓存/释放隐藏 WebView 后再重试。
                // 不落入注定失败的 legacy JNI，也不把原始 503 JSON 甩给用户。
                val prefill = MobiServerFirst.parsePrefillMemoryError(sf.error)
                if (prefill != null) {
                    hasTrackedState = false
                    Log.w("IrisMobiInfer", "server-first MoE prefill memory guard; return to host for memory relief: ${sf.error}")
                    return MobiGenOutcome(StopReason.ERROR, prefill.userMessage(), sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs, prefillMemory = prefill)
                }
                if (activeImageUris.isNotEmpty()) {
                    if (MobiVisionRecovery.isImageProcessFailure(sf.error)) {
                        if (visionRecovery == 0) {
                            // 第一次失败：把图片降到 320px 小图再试一次，视觉 token 和编码图显存占用都明显更小。
                            visionRecovery = 1
                            Log.w("IrisMobiInfer", "server-first vision encode failed (retry 320px): ${sf.error}")
                            val smaller = currentImages.mapNotNull { scaledJpegUri(it, maxSide = 320, quality = 82) }
                            if (smaller.isNotEmpty()) {
                                activeImageUris = smaller
                                msgs = buildMsgs(smaller)
                                try { Thread.sleep(400L) } catch (ie: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    hasTrackedState = false
                                    return MobiGenOutcome(StopReason.CANCELLED, null, sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs)
                                }
                                if (cancelled) {
                                    hasTrackedState = false
                                    return MobiGenOutcome(StopReason.CANCELLED, null, sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs)
                                }
                                continue
                            }
                        }
                        // 第二次仍失败（或小图重编码失败）：跳过图片，改纯文本继续，任务不再被截图识图卡死。
                        visionRecovery = 2
                        Log.w("IrisMobiInfer", "server-first vision failed twice; falling back to text-only: ${sf.error}")
                        activeImageUris = emptyList()
                        msgs = buildMsgs(emptyList(), MobiVisionRecovery.textOnlyNote)
                        if (!textOnlyNoticeEmitted) {
                            textOnlyNoticeEmitted = true
                            runCatching { emit(MobiVisionRecovery.visibleNotice) }
                        }
                        continue
                    }
                    hasTrackedState = false
                    Log.w("IrisMobiInfer", "server-first multimodal failed: ${sf.error}")
                    return MobiGenOutcome(StopReason.ERROR, "MobiInfer 识图请求失败：${sf.error}", sf.promptTokens, sf.generatedTokens, sf.promptMs, sf.decodeMs)
                }
                Log.w("IrisMobiInfer", "server-first failed before first piece (${sf.error}); falling back to legacy JNI")
                runCatching { e.nativeCancelGeneration() }
                break
            }
        }
        val effectiveSystem = legacySystem
        var firstPieceAt = 0L
        var count = 0
        var reason = StopReason.END
        val reply = StringBuilder()
        val historyAnswer = StringBuilder()
        var answerStarted = !thinkingOn
        val closeThink = "</think>"
        var scanTail = ""
        val continuesTracked = hasTrackedState && trackedSystem == effectiveSystem &&
            activeTurns.size == trackedTurns.size + 1 &&
            activeTurns.subList(0, trackedTurns.size) == trackedTurns
        if (!continuesTracked) Log.i("IrisMobiInfer", "prefix miss: sysSame=${trackedSystem == effectiveSystem} tracked=${trackedTurns.size} active=${activeTurns.size}")
        try {
            e.setEnableThinkingNative(thinkingOn)
            // Keep temperature 0.0 exact: MobiInfer selects its greedy/speculative fast path for temp == 0.
            e.setSamplingTemperatureNative(temperature.coerceIn(0f, 1.5f))
            runCatching { e.setToolSchemasNative(null) }
            if (!continuesTracked) {
                e.fullReset()
                hasTrackedState = false
                trackedTurns = emptyList()
                // Official flow: install the system prompt through processSystemPrompt() (it sets the
                // chat template), then replay only user/assistant turns through restoreHistory().
                if (effectiveSystem.isNotEmpty()) {
                    val rc = e.processSystemPrompt(effectiveSystem)
                    if (rc != 0) throw IllegalStateException("设置系统提示失败（$rc）")
                    // legacy 装的是带 MARKER_RULE 的 system，不是 server-first 的纯 system；下次走 server-first 要重装。
                    serverSystemInstalled = false
                }
                if (prior.isNotEmpty()) {
                    val roles = prior.map { it.role }.toTypedArray()
                    val texts = prior.map { it.content }.toTypedArray()
                    val rc = e.restoreHistory(roles, texts, IntArray(prior.size), emptyArray())
                    if (rc != 0) throw IllegalStateException("恢复历史失败（$rc）")
                }
            }
            if (cancelled) return MobiGenOutcome(StopReason.CANCELLED, null, 0, 0, 0, 0)
            runCatching { e.resetPerformanceStatsNative() }
            val rc = e.processUserPrompt(effectiveCurrent, maxNew)
            if (rc != 0) throw IllegalStateException("提交用户消息失败（$rc）：${e.lastErrorNative().orEmpty().trim()}")
            e.onPrefillProgress = null
            // Never break early: generateNextToken() must be drained until null, otherwise the native
            // reader stays active and the next submit fails with "A completion is already active".
            while (!cancelled) {
                val piece = e.generateNextToken() ?: break
                if (piece.isEmpty()) continue
                if (firstPieceAt == 0L) firstPieceAt = System.currentTimeMillis()
                count++
                if (!thinkingOn || answerStarted) {
                    reply.append(piece)
                    if (!thinkingOn || answerStarted) historyAnswer.append(piece)
                    emit(piece)
                } else {
                    val buf = scanTail + piece
                    val mIdx = buf.indexOf(ANSWER_MARKER)
                    val tIdx = buf.indexOf("<tool_call>")
                    val cIdx = buf.indexOf(closeThink)
                    val cutIdx = listOf(mIdx, tIdx, cIdx).filter { it >= 0 }.minOrNull() ?: -1
                    if (cutIdx >= 0) {
                        if (cutIdx > 0) {
                            val before = buf.substring(0, cutIdx)
                            reply.append(before)
                            emit(before)
                        }
                        val after = when (cutIdx) {
                            mIdx -> buf.substring(mIdx + ANSWER_MARKER.length).trimStart('\n', '\r', ' ', '\t')
                            cIdx -> buf.substring(cIdx + closeThink.length).trimStart('\n', '\r', ' ', '\t')
                            else -> buf.substring(cutIdx)
                        }
                        // 模型自己输出了 </think> 时直接沿用；否则补一个关闭标记并切到正文。
                        val bridge = if (cutIdx == cIdx) closeThink + "\n\n" else "\n</think>\n\n"
                        reply.append(bridge)
                        emit(bridge)
                        answerStarted = true
                        scanTail = ""
                        if (after.isNotEmpty()) {
                            reply.append(after)
                            historyAnswer.append(after)
                            emit(after)
                        }
                    } else {
                        val keep = minOf(buf.length, maxOf(ANSWER_MARKER.length, closeThink.length) - 1)
                        val safeLen = buf.length - keep
                        if (safeLen > 0) {
                            val safe = buf.substring(0, safeLen)
                            reply.append(safe)
                            emit(safe)
                        }
                        scanTail = buf.substring(safeLen)
                    }
                }
            }
            if (cancelled) {
                reason = StopReason.CANCELLED
            } else if (thinkingOn && !answerStarted) {
                // 模型没按分隔标记输出：把尾部思考补发出去并闭合思考块，交给 IRIDIS 的 ThinkOnly
                // / AgentLoop 机制处理（不再让界面永远停在「思考中」）。
                if (scanTail.isNotEmpty()) {
                    reply.append(scanTail)
                    emit(scanTail)
                    scanTail = ""
                }
                reply.append("\n</think>\n\n")
                emit("\n</think>\n\n")
                hasTrackedState = false
            }
        } catch (t: Throwable) {
            hasTrackedState = false
            runCatching { e.nativeCancelGeneration() }
            // fullReset() cancels any dangling native reader and clears stale messages, so the next
            // turn starts from a clean state instead of failing again.
            runCatching { e.fullReset() }
            val msg = t.message ?: t.javaClass.simpleName
            val err = runCatching { e.lastErrorNative() }.getOrNull()?.trim().orEmpty()
            val text = if (err.isNotEmpty() && !msg.contains(err)) "$msg（$err）" else msg
            // 3.7.176：即使 server-first 不可用而落到 legacy JNI，也把官方内存保护 JSON 翻成中文短提示。
            val prefill = MobiServerFirst.parsePrefillMemoryError(text)
            if (prefill != null) {
                Log.w("IrisMobiInfer", "legacy MoE prefill memory guard: ${text.take(500)}")
                return MobiGenOutcome(StopReason.ERROR, prefill.userMessage(), 0, 0, 0, 0, prefillMemory = prefill)
            }
            Log.w("IrisMobiInfer", "generate failed: $text")
            return MobiGenOutcome(StopReason.ERROR, text, 0, 0, 0, 0)
        }
        val now = System.currentTimeMillis()
        val wall = (now - started).coerceAtLeast(1)
        val perf = runCatching { e.readPerformanceStatsNative() }.getOrNull()
        val pMs = perf?.getOrNull(0)?.roundToLong()?.takeIf { it > 0 }
        val pTok = perf?.getOrNull(1)?.toInt()?.coerceAtLeast(0) ?: 0
        val dMs = perf?.getOrNull(2)?.roundToLong()?.takeIf { it > 0 }
        val dTok = perf?.getOrNull(3)?.toInt()?.coerceAtLeast(0) ?: 0
        val effTok = if (dTok > 0) dTok else count
        if (reason != StopReason.CANCELLED) {
            reason = if (effTok >= maxNew) StopReason.MAX_TOKENS else StopReason.END
            val answerText = historyAnswer.toString().trim()
            if ((!thinkingOn || answerStarted) && answerText.isNotEmpty()) {
                trackedSystem = effectiveSystem
                // IRIDIS 下一轮发回的历史只含正文（ThinkParser.stripForHistory 去掉 <think>），这里也只记正文。
                trackedTurns = activeTurns + Turn("assistant", answerText)
                hasTrackedState = true
            } else {
                hasTrackedState = false
            }
        } else {
            hasTrackedState = false
        }
        val effDecodeMs = dMs ?: if (firstPieceAt > 0) (now - firstPieceAt).coerceAtLeast(1) else wall
        val effPrefillMs = pMs ?: if (firstPieceAt > 0) (firstPieceAt - started).coerceAtLeast(1) else 0L
        Log.i("IrisMobiInfer", "turn done reason=$reason thinking=$thinkingOn answerStarted=$answerStarted tok=$effTok promptTok=$pTok prefillMs=$effPrefillMs decodeMs=$effDecodeMs tracked=$hasTrackedState")
        return MobiGenOutcome(reason, null, pTok, effTok, effPrefillMs, effDecodeMs)
    }

    fun cancel() {
        cancelled = true
        runCatching { activeHttp?.disconnect() }
        runCatching { engine?.nativeCancelGeneration() }
    }

    fun resetContext() {
        hasTrackedState = false
        trackedTurns = emptyList()
        serverSystemInstalled = false
        if (loaded) runCatching { engine?.fullReset() }
    }

    fun unload() {
        loaded = false
        hasTrackedState = false
        trackedTurns = emptyList()
        apiPort = 0
        apiToken = ""
        runCatching { activeHttp?.disconnect() }
        val e = engine ?: return
        runCatching { e.stopLocalApiNative() }
        runCatching { e.nativeCancelGeneration() }
        runCatching { e.unload() }
        engine = null
    }
}

/** Messenger protocol for the isolated `:mobiinfer` process. */
internal object MobiInferIpc {
    const val LOAD = 1
    const val GENERATE = 2
    const val CANCEL = 3
    const val RESET = 4
    const val UNLOAD = 5
    const val PROGRESS = 11
    const val LOAD_DONE = 12
    const val PIECE = 13
    const val GEN_DONE = 14

    /** 3.7.112：流式片段合并（首片立即发，之后按时间或字符数批量发）。 */
    const val PIECE_FLUSH_MS = 90L
    const val PIECE_FLUSH_CHARS = 160

    fun isMobiInferProcess(): Boolean =
        Build.VERSION.SDK_INT >= 28 && Application.getProcessName().endsWith(":mobiinfer")
}

/** Runs in its own `:mobiinfer` process, isolated from GenieX and every other IRIDIS engine. */
class MobiInferService : Service() {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "iris-mobiinfer") }
    @Volatile private var core: MobiCore? = null
    @Volatile private var activeGenId = 0
    private val messenger by lazy { Messenger(Handler(Looper.getMainLooper()) { msg -> handle(msg); true }) }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun sendTo(m: Messenger?, what: Int, arg1: Int = 0, data: Bundle? = null) {
        if (m == null) return
        runCatching {
            m.send(Message.obtain(null, what, arg1, 0).apply { if (data != null) this.data = data })
        }
    }

    private fun handle(msg: Message) {
        when (msg.what) {
            MobiInferIpc.LOAD -> {
                val reply = msg.replyTo
                val path = msg.data?.getString("path") ?: return
                val ctx = msg.data?.getInt("ctx", 262_144) ?: 262_144
                val mmproj = msg.data?.getString("mmproj")?.takeIf { it.isNotBlank() }
                val uncensored = msg.data?.getBoolean("uncensored", false) == true
                worker.execute {
                    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT) }
                    val c = core ?: MobiCore(applicationContext).also { core = it }
                    try {
                        val d = c.load(path, ctx, mmproj, uncensored) { p -> sendTo(reply, MobiInferIpc.PROGRESS, (p.coerceIn(0f, 1f) * 1000f).toInt()) }
                        sendTo(reply, MobiInferIpc.LOAD_DONE, data = Bundle().apply {
                            putBoolean("ok", true)
                            putString("backend", d.backend)
                            putString("backendCode", d.activeBackend.name)
                            putInt("ctx", d.contextLength)
                            putString("description", d.description)
                            putLong("parameterCount", d.parameterCount)
                            putBoolean("supportsThinking", d.supportsThinking)
                            putBoolean("vision", d.supportsVision)
                            putInt("pid", android.os.Process.myPid())
                        })
                    } catch (t: Throwable) {
                        sendTo(reply, MobiInferIpc.LOAD_DONE, data = Bundle().apply {
                            putBoolean("ok", false)
                            putString("error", t.message ?: t.javaClass.simpleName)
                        })
                    }
                }
            }
            MobiInferIpc.GENERATE -> {
                val reply = msg.replyTo
                val b = msg.data ?: return
                val id = b.getLong("id", 0L).toInt()
                activeGenId = id
                worker.execute {
                    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT) }
                    val c = core
                    if (c == null) {
                        sendTo(reply, MobiInferIpc.GEN_DONE, data = Bundle().apply { putString("error", "MobiInfer 模型尚未加载") })
                        return@execute
                    }
                    // 3.7.112：把子进程逐 token 的跨进程 PIECE 合并成约 90ms 一批再发，
                    // 减少 Binder 事务 / Bundle 分配和主进程的 StateFlow、Compose 刷新次数。
                    val pendingPiece = StringBuilder()
                    var lastPieceAt = 0L
                    var sentFirst = false
                    fun flushPiece() {
                        if (pendingPiece.isEmpty()) return
                        val text = pendingPiece.toString()
                        pendingPiece.setLength(0)
                        lastPieceAt = android.os.SystemClock.uptimeMillis()
                        sendTo(reply, MobiInferIpc.PIECE, data = Bundle().apply { putString("text", text) })
                    }
                    val out = try {
                        c.generate(
                            system = b.getString("system").orEmpty(),
                            priorRoles = (b.getStringArray("roles") ?: emptyArray()).toList(),
                            priorTexts = (b.getStringArray("texts") ?: emptyArray()).toList(),
                            current = b.getString("current").orEmpty(),
                            maxNew = b.getInt("maxNew", 2048),
                            temperature = b.getFloat("temperature", 0.7f),
                            disableThinking = b.getBoolean("disableThinking", false),
                            currentImages = b.getStringArrayList("currentImages") ?: emptyList(),
                            emit = { piece ->
                                pendingPiece.append(piece)
                                val now = android.os.SystemClock.uptimeMillis()
                                if (!sentFirst || now - lastPieceAt >= MobiInferIpc.PIECE_FLUSH_MS || pendingPiece.length >= MobiInferIpc.PIECE_FLUSH_CHARS) {
                                    sentFirst = true
                                    flushPiece()
                                }
                            },
                        )
                    } finally {
                        flushPiece()
                    }
                    sendTo(reply, MobiInferIpc.GEN_DONE, data = Bundle().apply {
                        putString("reason", out.reason.name)
                        out.error?.let { putString("error", it) }
                        putInt("promptTokens", out.promptTokens)
                        putInt("generatedTokens", out.generatedTokens)
                        putLong("prefillMs", out.prefillMs)
                        putLong("decodeMs", out.decodeMs)
                        out.prefillMemory?.let { pm ->
                            putBoolean("prefillMemory", true)
                            pm.availableMiB?.let { putInt("prefillAvailableMiB", it) }
                            pm.reserveMiB?.let { putInt("prefillReserveMiB", it) }
                            pm.chunkMiB?.let { putInt("prefillChunkMiB", it) }
                            putInt("prefillRequiredSlots", pm.requiredSlots)
                        }
                    })
                    if (activeGenId == id) activeGenId = 0
                }
            }
            MobiInferIpc.CANCEL -> {
                val id = msg.arg1
                if (id == 0 || id == activeGenId) core?.cancel()
            }
            MobiInferIpc.RESET -> worker.execute { core?.resetContext() }
            MobiInferIpc.UNLOAD -> worker.execute {
                runCatching { core?.unload() }
                stopSelf()
                // 3.7.93：卸载后让 :mobiinfer 进程真正退出，立刻把 ~20GB 内存还给系统，避免切模型时误报内存不足。
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    android.os.Process.killProcess(android.os.Process.myPid())
                }, 150L)
            }
        }
    }

    override fun onDestroy() {
        runCatching { core?.cancel() }
        // Let a queued UNLOAD task finish; if the process is killed instead, the OS reclaims it.
        worker.shutdown()
        super.onDestroy()
    }
}

internal data class MobiGenerateRequest(
    val system: String,
    val priorRoles: List<String>,
    val priorTexts: List<String>,
    val current: String,
    val maxNew: Int,
    val temperature: Float,
    val disableThinking: Boolean,
    val currentImages: List<String> = emptyList(),
)

internal class RemoteMobiInfer private constructor(private val context: Context) {
    data class LoadResult(val backend: String, val backendCode: String, val ctx: Int, val description: String, val parameterCount: Long, val supportsThinking: Boolean, val supportsVision: Boolean = false, val pid: Int = 0)
    data class GenDone(
        val reason: StopReason,
        val error: String?,
        val promptTokens: Int,
        val generatedTokens: Int,
        val prefillMs: Long,
        val decodeMs: Long,
        val prefillMemory: MobiServerFirst.PrefillMemory? = null,
    )
    interface Listener {
        fun onPiece(text: String)
        fun onDone(done: GenDone)
    }

    private val clientThread = HandlerThread("iris-mobiinfer-client").apply { start() }
    private val clientHandler = Handler(clientThread.looper)
    private val sessions = ConcurrentHashMap<Long, Listener>()
    private val seq = AtomicLong(1)
    @Volatile private var service: Messenger? = null
    @Volatile private var bound = false
    @Volatile private var pendingLoadFail: ((String) -> Unit)? = null
    /** 3.7.113: main-process engine listens for unexpected :mobiinfer process death. */
    @Volatile var onProcessLost: (() -> Unit)? = null
    @Volatile private var deathReported = false

    private fun onDied(reason: String) {
        val fail = pendingLoadFail
        pendingLoadFail = null
        fail?.invoke(reason)
        for (id in sessions.keys.toList()) sessions.remove(id)?.onDone(GenDone(StopReason.ERROR, reason, 0, 0, 0, 0))
        if (MobiProcessExit.isExit(reason)) {
            val first = !deathReported
            deathReported = true
            if (first) runCatching { onProcessLost?.invoke() }
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            deathReported = false
            val m = binder?.let { Messenger(it) }
            service = m
            runCatching { binder?.linkToDeath({ if (service === m) { service = null; bound = false; onDied(MobiProcessExit.MESSAGE) } }, 0) }
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null; bound = false; onDied(MobiProcessExit.MESSAGE) }
        override fun onBindingDied(name: ComponentName?) { service = null; bound = false; onDied(MobiProcessExit.MESSAGE) }
        override fun onNullBinding(name: ComponentName?) { service = null; bound = false; onDied("MobiInfer 推理进程启动失败") }
    }

    private suspend fun connect(): Messenger {
        service?.let { return it }
        synchronized(this) {
            if (!bound) {
                bound = runCatching {
                    context.bindService(Intent(context, MobiInferService::class.java), conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
                }.getOrDefault(false)
            }
        }
        if (!bound) throw EngineException("无法启动 MobiInfer 推理进程")
        val svc = withTimeoutOrNull(12_000) {
            while (service == null) delay(20)
            service
        }
        return svc ?: throw EngineException("MobiInfer 推理进程启动超时")
    }

    suspend fun load(modelPath: String, ctx: Int, mmprojPath: String? = null, uncensored: Boolean = false, onProgress: (Float) -> Unit): LoadResult {
        val svc = connect()
        return suspendCancellableCoroutine { cont ->
            val handler = Handler(clientHandler.looper) { msg ->
                when (msg.what) {
                    MobiInferIpc.PROGRESS -> { if (cont.isActive) onProgress(msg.arg1 / 1000f); true }
                    MobiInferIpc.LOAD_DONE -> {
                        pendingLoadFail = null
                        val d = msg.data
                        if (cont.isActive) {
                            if (d?.getBoolean("ok") == true) {
                                cont.resume(LoadResult(
                                    backend = d.getString("backend").orEmpty(),
                                    backendCode = d.getString("backendCode").orEmpty(),
                                    ctx = d.getInt("ctx", 262_144),
                                    description = d.getString("description").orEmpty(),
                                    parameterCount = d.getLong("parameterCount", 35_000_000_000L),
                                    supportsThinking = d.getBoolean("supportsThinking", true),
                                    supportsVision = d.getBoolean("vision", false),
                                    pid = d.getInt("pid", 0),
                                ))
                            } else {
                                cont.resumeWithException(EngineException(d?.getString("error") ?: "MobiInfer 加载失败"))
                            }
                        }
                        true
                    }
                    else -> true
                }
            }
            pendingLoadFail = { err -> if (cont.isActive) cont.resumeWithException(EngineException(err)) }
            cont.invokeOnCancellation {
                pendingLoadFail = null
                runCatching { svc.send(Message.obtain(null, MobiInferIpc.CANCEL, 0, 0)) }
            }
            val m = Message.obtain(null, MobiInferIpc.LOAD).apply {
                replyTo = Messenger(handler)
                data = Bundle().apply { putString("path", modelPath); putInt("ctx", ctx); putString("mmproj", mmprojPath.orEmpty()); putBoolean("uncensored", uncensored) }
            }
            runCatching { svc.send(m) }.onFailure {
                pendingLoadFail = null
                if (cont.isActive) cont.resumeWithException(EngineException("MobiInfer 进程通信失败：${it.message}"))
            }
        }
    }

    suspend fun startGenerate(req: MobiGenerateRequest, listener: Listener): Long {
        val svc = connect()
        val id = seq.getAndIncrement()
        val reply = Messenger(Handler(clientHandler.looper) { msg ->
            when (msg.what) {
                MobiInferIpc.PIECE -> { listener.onPiece(msg.data?.getString("text").orEmpty()); true }
                MobiInferIpc.GEN_DONE -> {
                    val l = sessions.remove(id)
                    if (l != null) {
                        val d = msg.data
                        val err = d?.getString("error")
                        val prefillMemory = if (d?.getBoolean("prefillMemory") == true) {
                            MobiServerFirst.PrefillMemory(
                                availableMiB = if (d.containsKey("prefillAvailableMiB")) d.getInt("prefillAvailableMiB") else null,
                                reserveMiB = if (d.containsKey("prefillReserveMiB")) d.getInt("prefillReserveMiB") else null,
                                chunkMiB = if (d.containsKey("prefillChunkMiB")) d.getInt("prefillChunkMiB") else null,
                                requiredSlots = d.getInt("prefillRequiredSlots", 0),
                            )
                        } else null
                        if (err != null) {
                            l.onDone(GenDone(StopReason.ERROR, err, 0, 0, 0, 0, prefillMemory = prefillMemory))
                        } else {
                            val reason = runCatching { StopReason.valueOf(d?.getString("reason") ?: "END") }.getOrDefault(StopReason.END)
                            l.onDone(GenDone(
                                reason = reason,
                                error = null,
                                promptTokens = d?.getInt("promptTokens") ?: 0,
                                generatedTokens = d?.getInt("generatedTokens") ?: 0,
                                prefillMs = d?.getLong("prefillMs") ?: 0L,
                                decodeMs = d?.getLong("decodeMs") ?: 0L,
                            ))
                        }
                    }
                    true
                }
                else -> true
            }
        })
        sessions[id] = listener
        val m = Message.obtain(null, MobiInferIpc.GENERATE).apply {
            replyTo = reply
            data = Bundle().apply {
                putLong("id", id)
                putString("system", req.system)
                putStringArray("roles", req.priorRoles.toTypedArray())
                putStringArray("texts", req.priorTexts.toTypedArray())
                putString("current", req.current)
                putInt("maxNew", req.maxNew)
                putFloat("temperature", req.temperature)
                putBoolean("disableThinking", req.disableThinking)
                putStringArrayList("currentImages", ArrayList(req.currentImages))
            }
        }
        runCatching { svc.send(m) }.onFailure {
            sessions.remove(id)
            throw EngineException("MobiInfer 进程通信失败：${it.message}")
        }
        return id
    }

    fun cancel(id: Long) {
        runCatching { service?.send(Message.obtain(null, MobiInferIpc.CANCEL, id.toInt(), 0)) }
    }

    suspend fun reset() {
        val svc = service ?: return
        runCatching { svc.send(Message.obtain(null, MobiInferIpc.RESET)) }
    }

    /** 3.7.118: drop the connection immediately after a stalled generation; caller kills the process pid. */
    suspend fun hardRelease() {
        pendingLoadFail = null
        for (id in sessions.keys.toList()) sessions.remove(id)?.onDone(GenDone(StopReason.ERROR, "MobiInfer 已重启", 0, 0, 0, 0))
        runCatching { service?.send(Message.obtain(null, MobiInferIpc.UNLOAD)) }
        service = null
        bound = false
        runCatching { context.unbindService(conn) }
    }

    suspend fun unloadAndRelease() {
        val svc = service
        pendingLoadFail = null
        for (id in sessions.keys.toList()) sessions.remove(id)?.onDone(GenDone(StopReason.ERROR, "模型已卸载", 0, 0, 0, 0))
        if (svc != null) {
            runCatching { svc.send(Message.obtain(null, MobiInferIpc.UNLOAD)) }
        }
        service = null
        bound = false
        runCatching { context.unbindService(conn) }
        // 3.7.93：等 :mobiinfer 进程退出（最多约 4 秒）。不等的话，马上加载生图/识图模型会看到可用内存仍很低。
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val selfPid = android.os.Process.myPid()
        var listWorks = false
        for (i in 0 until 24) {
            kotlinx.coroutines.delay(160)
            val procs = runCatching { am?.runningAppProcesses }.getOrNull().orEmpty()
            if (i == 0) listWorks = procs.any { it.pid == selfPid }
            if (listWorks) {
                val alive = procs.any { it.pid != selfPid && it.processName.endsWith(":mobiinfer") }
                if (!alive && i >= 1) return
            } else if (i >= 7) {
                return // 系统拿不到进程列表时，最少等 ~1.1 秒让系统回收
            }
        }
    }

    companion object {
        @Volatile private var instance: RemoteMobiInfer? = null
        fun get(context: Context): RemoteMobiInfer =
            instance ?: synchronized(this) { instance ?: RemoteMobiInfer(context.applicationContext).also { instance = it } }
    }
}

/**
 * IRIDIS engine backed by the bundled MobiInfer v0.5.14 Hexagon NPU runtime, executed in the
 * dedicated `:mobiinfer` process (IPC proxy). Keeping the runtime out of the main process prevents
 * MobiInfer's libggml 与 libllama 运行库 (same SONAMEs as GenieX) from breaking other models' NPU loads.
 */
class MobiEngine(private val context: Context) : InferenceEngine {
    @Volatile private var loaded = false
    /** 3.7.113: set from RemoteMobiInfer.onProcessLost (linkToDeath / onBindingDied). */
    @Volatile private var processDead = false
    override val backendProcessDied: Boolean get() = processDead
    @Volatile private var contextSize = 262_144
    @Volatile private var activeGenId = 0L
    @Volatile private var servicePid = 0
    @Volatile private var thermalStopped = false
    private val remote by lazy { RemoteMobiInfer.get(context) }

    /** Battery temp read in the main process; used to freeze/thaw the isolated :mobiinfer process. */
    private fun readBatteryTempC(): Float {
        val i = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val t = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return if (t == Int.MIN_VALUE) Float.NaN else t / 10f
    }

    /**
     * 3.7.77 暂停温度：MobiInfer 的 llama.cpp 服务端在后台线程持续解码，只停止拉 token 并不能停算。
     * 这里用 SIGSTOP 冻结整个独立的 :mobiinfer 进程（线程、原生 decoder、KV 状态全部原地停住），
     * 温度降到设定值以下 2°C 后用 SIGCONT 解冻，从同一个 token 边界继续。
     */
    private fun resumeThermal() {
        if (!thermalStopped) return
        thermalStopped = false
        val pid = servicePid
        if (pid > 0) runCatching { android.system.Os.kill(pid, 18) }
        ThermalGovernor.reportPause(false, ThermalGovernor.tempC, ThermalGovernor.pauseC)
    }

    override suspend fun load(model: LocalModel, config: LoadConfig, onProgress: (Float) -> Unit): ModelDetails {
        return withContext(Dispatchers.IO) {
            onProgress(0.03f)
            val dir = File(model.path)
            val spec0 = MobiBundle.specForDir(dir) ?: MobiBundle.QWEN4_Q2K
            MobiBundle.mainFile(dir) ?: throw EngineException("MobiInfer 模型缺少主文件：${spec0.mainPath}")
            val experts = MobiBundle.expertsDir(dir) ?: throw EngineException("MobiInfer 模型缺少专家目录：${spec0.expertsDir}")
            if (!File(experts, "manifest.json").isFile) {
                throw EngineException("MobiInfer 专家目录缺少 manifest.json，请重新下载完整的 NPU 分块包")
            }
            // 3.7.88：按用户选择的上下文加载（2K–256K），默认 256K 由 EffectiveModelConfig 给出。
            val ctx = config.contextLength.coerceIn(2_048, 262_144)
            // 3.7.187（v0.5.14）：在加载模型前把 KV Cache 精度写入共享 cacheDir/kv_cache_type.pref，
            // :mobiinfer 进程的 native runtime 会在 load 时读取；auto = 删除文件走官方默认策略。
            runCatching { MobiKvPrecision.syncPrefFile(context.cacheDir, config.mobiKvPrecision) }
                .onFailure { Log.w("IrisMobiInfer", "sync kv precision pref failed: ${it.message}") }
            Log.i("IrisMobiInfer", "load: kv precision=${MobiKvPrecision.normalize(config.mobiKvPrecision)}")
            processDead = false
            remote.onProcessLost = {
                processDead = true
                loaded = false
            }
            val r = try {
                remote.load(model.path, ctx, config.mmprojPath, config.mobiUncensored) { p -> onProgress((0.05f + 0.95f * p.coerceIn(0f, 1f))) }
            } catch (t: Throwable) {
                if (t is EngineException) throw t
                throw EngineException("MobiInfer 加载失败：${t.message ?: t.javaClass.simpleName}", t)
            }
            loaded = true
            processDead = false
            contextSize = r.ctx
            servicePid = r.pid
            val activeBackend = when (r.backendCode.uppercase()) {
                "NPU" -> Backend.NPU
                "GPU" -> Backend.GPU
                else -> Backend.CPU
            }
            onProgress(1f)
            ModelDetails(
                description = r.description.ifEmpty { "Qwen4-35B-A3B · MobiInfer Hexagon NPU" },
                parameterCount = r.parameterCount,
                contextLength = r.ctx,
                trainContextLength = 262_144,
                supportsThinking = r.supportsThinking,
                supportsVision = r.supportsVision,
                supportsAudio = false,
                hasChatTemplate = true,
                backend = r.backend,
                activeBackend = activeBackend,
            )
        }
    }

    override fun generate(history: List<PromptMessage>, params: SamplingConfig): Flow<GenEvent> = callbackFlow {
        if (!loaded) {
            trySend(GenEvent.Done(StopReason.ERROR, null,
                if (processDead) MobiProcessExit.MESSAGE else "MobiInfer 模型尚未加载"))
            close()
            return@callbackFlow
        }
        val system = history.filter { it.role == PromptMessage.SYSTEM && it.content.isNotBlank() }
            .joinToString("\n\n") { it.content }
        val turns = history.filter { it.role != PromptMessage.SYSTEM && (it.content.isNotEmpty() || it.images.isNotEmpty()) }
        val lastUser = turns.indexOfLast { it.role == PromptMessage.USER }
        if (lastUser < 0) {
            trySend(GenEvent.Done(StopReason.ERROR, null, "没有可发送的用户消息"))
            close()
            return@callbackFlow
        }
        val active = turns.subList(0, lastUser + 1).map {
            (if (it.role == PromptMessage.ASSISTANT) "assistant" else "user") to it.content
        }
        val current = active.last().second
        val prior = active.subList(0, active.size - 1)
        // 3.7.188：不再在客户端硬封顶 32768；长上下文模型的安全输出额度由上层按剩余上下文计算，
        // 服务端/引擎会在上下文窗口末尾自然停止。
        val maxNew = if (params.maxNewTokens > 0) params.maxNewTokens else 2048
        val req = MobiGenerateRequest(
            system = system,
            priorRoles = prior.map { it.first },
            priorTexts = prior.map { it.second },
            current = current,
            maxNew = maxNew,
            temperature = params.temperature,
            disableThinking = params.disableThinking,
            currentImages = turns[lastUser].images,
        )
        // 3.7.106: 温控暂停期间 :mobiinfer 被 SIGSTOP，服务端按墙上时钟算出的 decodeMs 会把暂停时间
        // 也算进去；这里在主进程按「暂停开始→恢复」累计，按发生阶段（首 token 前=prefill，之后=decode）
        // 从 stats 里扣掉，界面上的 tok/s 才是真实解码速度（用时仍保留真实等待时间）。
        val pauseLock = Any()
        var pauseStartedMs = 0L
        var decodePauseMs = 0L
        var prefillPauseMs = 0L
        var sawFirstPiece = false
        var firstPieceAtMs = 0L
        fun nowMs() = android.os.SystemClock.elapsedRealtime()
        fun beginPause() { synchronized(pauseLock) { if (pauseStartedMs == 0L) pauseStartedMs = nowMs() } }
        fun endPause() {
            synchronized(pauseLock) {
                if (pauseStartedMs > 0L) {
                    val d = (nowMs() - pauseStartedMs).coerceAtLeast(0L)
                    if (sawFirstPiece) decodePauseMs += d else prefillPauseMs += d
                    pauseStartedMs = 0L
                }
            }
        }
        fun pauseSnapshot(): Pair<Long, Long> = synchronized(pauseLock) {
            var d = decodePauseMs
            var p = prefillPauseMs
            if (pauseStartedMs > 0L) {
                val x = (nowMs() - pauseStartedMs).coerceAtLeast(0L)
                if (sawFirstPiece) d += x else p += x
            }
            d to p
        }
        // 3.7.77: 冻结/解冻 :mobiinfer 进程，真正停掉后台解码功耗，而不是只停读 token。
        val thermalJob = launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    val limit = ThermalGovernor.pauseC
                    val t = readBatteryTempC()
                    if (!t.isNaN()) ThermalGovernor.onTemperature(t)
                    if (limit <= 0) {
                        if (thermalStopped) { endPause(); resumeThermal() }
                    } else if (!thermalStopped && !t.isNaN() && t >= limit) {
                        val pid = servicePid
                        if (pid > 0 && runCatching { android.system.Os.kill(pid, 19) }.isSuccess) {
                            thermalStopped = true
                            beginPause()
                            ThermalGovernor.reportPause(true, t, limit)
                            Log.i("IrisMobiInfer", "thermal SIGSTOP pid=$pid at $t°C (limit ${limit}°C)")
                        }
                    } else if (thermalStopped && (t.isNaN() || t <= limit - ThermalGovernor.PAUSE_HYSTERESIS_C)) {
                        endPause()
                        resumeThermal()
                        Log.i("IrisMobiInfer", "thermal SIGCONT pid=$servicePid at $t°C")
                    }
                    delay(250)
                }
            } finally {
                endPause()
                resumeThermal()
            }
        }
        val currentId = java.util.concurrent.atomic.AtomicLong(0L)
        var prefillRetries = 0
        val maxPrefillRetries = 3
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finalDone(ev: GenEvent.Done) {
            if (!finished.compareAndSet(false, true)) return
            trySend(ev)
            close()
        }
        lateinit var listener: RemoteMobiInfer.Listener
        listener = object : RemoteMobiInfer.Listener {
            override fun onPiece(text: String) {
                if (finished.get()) return
                if (text.isNotEmpty()) {
                    synchronized(pauseLock) {
                        if (!sawFirstPiece) {
                            sawFirstPiece = true
                            firstPieceAtMs = nowMs()
                        }
                    }
                    trySend(GenEvent.Piece(text))
                }
            }
            override fun onDone(done: RemoteMobiInfer.GenDone) {
                if (finished.get()) return
                endPause()
                if (done.error != null) {
                    if (MobiBackendFatal.isFatal(done.error)) {
                        Log.w("IrisMobiInfer", "fatal DSP backend error; recycle :mobiinfer and auto-reload: ${done.error}")
                        launch(Dispatchers.IO) { runCatching { recycleAfterStall() } }
                        finalDone(GenEvent.Done(StopReason.ERROR, null, MobiBackendFatal.userMessage))
                        return
                    }
                    // 3.7.177/3.7.189：主进程入口兜底解析官方内存保护；能恢复时先真正释放 IRIDIS 自己的内存，
                    // 再静默重试当前这一轮，而不是在服务进程里空等两次后直接把红字抛给用户。
                    val prefill = done.prefillMemory ?: MobiServerFirst.parsePrefillMemoryError(done.error)
                    if (prefill != null && prefill.recoverable && !sawFirstPiece && prefillRetries < maxPrefillRetries) {
                        prefillRetries++
                        val attempt = prefillRetries
                        // 3.7.192：等待目标改为官方实际需要的 reserve + chunk（如 512+34=546），不再抬高到 560；
                        // 每次等待放宽到 8 秒，给 Chromium 销毁后渲染进程退出/内核回收留时间。
                        val targetMiB = prefill.neededMiB ?: 560
                        Log.w("IrisMobiInfer", "prefill memory guard; release + retry $attempt/$maxPrefillRetries target=${targetMiB}MiB avail=${com.iris.localai.util.MemoryRelief.availableMiB()}MiB")
                        launch(Dispatchers.IO) {
                            val before = com.iris.localai.util.MemoryRelief.availableMiB()
                            runCatching { com.iris.localai.util.MemoryRelief.releaseForNpuRetry(context) }
                            val after = com.iris.localai.util.MemoryRelief.awaitAvailableMiB(targetMiB, 8_000L)
                            Log.w("IrisMobiInfer", "memory relief before=${before}MiB after=${after}MiB target=${targetMiB}MiB (retry $attempt)")
                            if (finished.get() || !isActive) return@launch
                            val newId = try {
                                remote.startGenerate(req, listener)
                            } catch (t: Throwable) {
                                finalDone(GenEvent.Done(StopReason.ERROR, null, t.message ?: t.javaClass.simpleName))
                                return@launch
                            }
                            if (finished.get()) {
                                remote.cancel(newId)
                                return@launch
                            }
                            currentId.set(newId)
                            activeGenId = newId
                        }
                        return
                    }
                    finalDone(GenEvent.Done(StopReason.ERROR, null, prefill?.userMessage() ?: done.error))
                } else {
                    val doneAtMs = nowMs()
                    val (dPause, pPause) = pauseSnapshot()
                    // 3.7.177：tok/s 改为按主进程实测「首字 → 结束」扣除温控暂停，和服务端 timings 是否
                    // 已含暂停无关。3.7.106 从服务端 decodeMs 硬扣暂停，暂停很久时会把分母扣到接近 0ms，
                    // 导致 1080 tok/s 这种被放大的假速度；老逻辑只在没有首字时间时作为兜底。
                    val adjDecodeMs = effectiveDecodeMs(firstPieceAtMs, doneAtMs, dPause, done.decodeMs)
                    val adjPrefillMs = if (done.prefillMs > 0) (done.prefillMs - pPause).coerceAtLeast(1L) else 0L
                    if (dPause > 0 || pPause > 0) Log.i("IrisMobiInfer", "thermal pause excluded: decodePause=${dPause}ms prefillPause=${pPause}ms rawDecode=${done.decodeMs}ms localFirst=${if (firstPieceAtMs > 0) doneAtMs - firstPieceAtMs else 0}ms -> ${adjDecodeMs}ms")
                    val stats = GenerationStats(
                        promptTokens = done.promptTokens,
                        reusedTokens = 0,
                        generatedTokens = done.generatedTokens,
                        prefillMs = adjPrefillMs,
                        generateMs = adjDecodeMs,
                    )
                    finalDone(GenEvent.Done(done.reason, stats))
                }
            }
        }
        val id = try {
            remote.startGenerate(req, listener)
        } catch (t: Throwable) {
            finalDone(GenEvent.Done(StopReason.ERROR, null, t.message ?: t.javaClass.simpleName))
            return@callbackFlow
        }
        currentId.set(id)
        activeGenId = id
        awaitClose {
            finished.set(true)
            thermalJob.cancel()
            endPause()
            resumeThermal()
            val cid = currentId.get()
            remote.cancel(cid)
            if (activeGenId == cid) activeGenId = 0L
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    override fun cancel() {
        resumeThermal()
        val id = activeGenId
        remote.cancel(id)
    }

    override suspend fun recycleAfterStall() {
        resumeThermal()
        loaded = false
        processDead = true
        activeGenId = 0L
        val pid = servicePid
        servicePid = 0
        // 3.7.118: a stuck llama-server may ignore CANCEL/UNLOAD; unbind and SIGKILL :mobiinfer
        // so the auto-reload starts a fresh runtime. Same UID, so Os.kill(pid, 9) is allowed.
        runCatching { remote.hardRelease() }
        if (pid > 0) runCatching { android.system.Os.kill(pid, 9) }
    }

    override suspend fun resetContext() {
        resumeThermal()
        if (loaded) runCatching { remote.reset() }
    }

    override suspend fun unload() {
        resumeThermal()
        remote.onProcessLost = null
        processDead = false
        loaded = false
        activeGenId = 0L
        runCatching { remote.unloadAndRelease() }
    }
}