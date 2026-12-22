package com.iris.localai.engine.mobi

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.iris.localai.data.GenerationStats
import com.iris.localai.data.LocalModel
import com.iris.localai.engine.Backend
import com.iris.localai.engine.EngineException
import com.iris.localai.engine.GenEvent
import com.iris.localai.engine.InferenceEngine
import com.iris.localai.engine.LoadConfig
import com.iris.localai.engine.ModelDetails
import com.iris.localai.engine.PromptMessage
import com.iris.localai.engine.SamplingConfig
import com.iris.localai.engine.StopReason
import com.mobiinfer.demo.LlamaEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File

/** Layout of a MobiInfer Qwen4-35B-A3B NPU bundle (same layout its official Android app uses). */
object MobiBundle {
    const val ENGINE_ID = "mobiinfer"
    const val MAIN_NAME = "qwen4-les-hexagon.gguf"
    const val EXPERTS_DIR = "experts-htp-tiled"
    const val DISPLAY_NAME = "Qwen4-35B-A3B (MobiInfer NPU)"
    const val TOTAL_BYTES = 25_504_863_028L

    /** Main GGUF: `<bundle>/models/qwen4-les-hexagon.gguf`, or directly in the bundle root. */
    fun mainFile(dir: File): File? = sequenceOf(File(dir, "models/$MAIN_NAME"), File(dir, MAIN_NAME))
        .firstOrNull { it.isFile && it.length() > 0L }

    fun expertsDir(dir: File): File? = File(dir, EXPERTS_DIR).takeIf { it.isDirectory }

    fun mmprojFile(dir: File): File? = File(dir, "models/mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf")
        .takeIf { it.isFile && it.length() > 0L }

    fun draftFile(dir: File): File? = File(dir, "models/Qwen4-35B-A3B-Dflash2-Q4_0.gguf")
        .takeIf { it.isFile && it.length() > 0L }

    /**
     * Recognise the bundle by its key payloads rather than by folder name. The experts manifest is
     * what MobiInfer's MoE runtime probes, so a folder without it is not a runnable NPU bundle.
     */
    fun isBundle(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val main = mainFile(dir) ?: return false
        val experts = expertsDir(dir) ?: return false
        return File(experts, "manifest.json").isFile && main.length() > 1L * 1024 * 1024
    }

    fun displayName(folderName: String): String = if (folderName.contains("qwen4", ignoreCase = true) ||
        folderName.contains("mobi", ignoreCase = true) || folderName.contains("35b", ignoreCase = true)
    ) DISPLAY_NAME else folderName
}

/** One process-wide MobiInfer runtime; its native backend registry is process-global. */
internal object MobiNativeHolder {
    private const val TAG = "IrisMobiInfer"
    private const val ASSET_DIR = "mobiinfer"
    private val FILES = listOf(
        "libmobishim.so", "libmobiinfer.so", "libomni.so", "libmtmd.so", "libllama-common.so",
        "libllama.so", "libggml.so", "libggml-cpu.so", "libggml-base.so", "libggml-hexagon.so",
        "libomp.so", "libggml-vulkan.so", "libggml-htp-v73.so", "libggml-htp-v75.so",
        "libggml-htp-v79.so", "libggml-htp-v81.so", "libggml-htp-v85.so",
    )
    @Volatile private var instance: LlamaEngine? = null

    /**
     * Extract the prebuilt runtime from assets once per app version and load it from app files.
     * IRIDIS's packaging excludes third-party libllama/libggml/.so files from jniLibs (they come
     * from the GenieX AAR); keeping MobiInfer's copies in assets avoids both that filter and any
     * collision with the app's own libiris_llama.so.
     */
    fun ensureInitialized(context: Context): LlamaEngine {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val ver = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode }
                .getOrDefault(0L)
            val root = File(context.filesDir, "mobiinfer")
            val dir = File(root, "v$ver")
            val marker = File(dir, ".ok")
            if (!marker.isFile) {
                root.listFiles()?.forEach { if (it != dir) it.deleteRecursively() }
                dir.mkdirs()
                for (name in FILES) {
                    val dst = File(dir, name)
                    val tmp = File(dir, "$name.tmp")
                    context.assets.open("$ASSET_DIR/$name").use { inp ->
                        tmp.outputStream().buffered(1 shl 20).use { out -> inp.copyTo(out, 1 shl 20) }
                    }
                    if (!tmp.renameTo(dst)) throw java.io.IOException("rename $name")
                }
                marker.writeText("ok")
            }
            System.load(File(dir, "libmobishim.so").absolutePath)
            val e = LlamaEngine()
            e.init(dir.absolutePath, true, null)
            runCatching { e.nativeSetCacheDir(context.cacheDir.absolutePath) }
                .onFailure { Log.w(TAG, "setCacheDir failed: ${it.message}") }
            instance = e
            return e
        }
    }
}

/**
 * IRIDIS engine backed by the bundled MobiInfer v0.5.10 Hexagon NPU runtime.
 *
 * Qwen4-35B-A3B runs as a tiled-expert GGUF bundle: the dense backbone stays in Arm memory and
 * the 40 expert layers stream from `experts-htp-tiled` to the Hexagon HTP on demand. The runtime
 * keeps its own chat history internally, so for every turn we seed the full history via
 * restoreHistory (system + earlier turns) and submit only the newest user message.
 */
class MobiEngine(private val context: Context) : InferenceEngine {
    @Volatile private var loaded = false
    @Volatile private var cancelled = false
    @Volatile private var contextSize = 16_384
    @Volatile private var engine: LlamaEngine? = null

    override suspend fun load(model: LocalModel, config: LoadConfig, onProgress: (Float) -> Unit): ModelDetails {
        return withContext(Dispatchers.IO) {
            onProgress(0.03f)
            val dir = File(model.path)
            val main = MobiBundle.mainFile(dir)
                ?: throw EngineException("MobiInfer 模型缺少主文件：${MobiBundle.MAIN_NAME}")
            val experts = MobiBundle.expertsDir(dir)
                ?: throw EngineException("MobiInfer 模型缺少专家目录：${MobiBundle.EXPERTS_DIR}")
            if (!File(experts, "manifest.json").isFile) {
                throw EngineException("MobiInfer 专家目录缺少 manifest.json，请重新下载完整的 NPU 分块包")
            }
            val ctx = config.contextLength.takeIf { it > 0 }?.coerceIn(1024, 16_384) ?: 16_384
            val mi = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mi)
            val totalMb = (mi.totalMem / (1024L * 1024L)).toInt().takeIf { it > 0 } ?: 12_288
            val budgetMb = (((totalMb - 3072) / 100) * 100).coerceIn(2048, 10_200)

            val e = try {
                MobiNativeHolder.ensureInitialized(context)
            } catch (t: Throwable) {
                throw EngineException("无法加载 MobiInfer 原生引擎：${t.message ?: t.javaClass.simpleName}", t)
            }
            engine = e
            cancelled = false
            onProgress(0.15f)
            e.setElasticResizeEnabledNative(false)
            runCatching { e.setImageTokenLimitsNative(64, 1024) }
            e.setEnableThinkingNative(true)
            e.setSamplingTemperatureNative(0.7f)
            e.onPrefillProgress = { processed, total, _, _ ->
                if (total > 0) runCatching { onProgress(0.15f + 0.35f * (processed.toFloat() / total).coerceIn(0f, 1f)) }
            }
            try {
                val rc = e.load(main.absolutePath, experts.absolutePath, budgetMb, ctx)
                if (rc != 0) throw EngineException("MobiInfer 加载模型失败（$rc）：${e.lastErrorNative().orEmpty().trim()}")
                onProgress(0.55f)
                val prep = e.prepare()
                if (prep != 0) throw EngineException("MobiInfer 启动 NPU 推理失败（$prep）：${e.lastErrorNative().orEmpty().trim()}")
            } catch (t: Throwable) {
                withContext(NonCancellable) { runCatching { e.unload() } }
                engine = null
                throw if (t is EngineException) t else EngineException("MobiInfer 加载失败：${t.message ?: t.javaClass.simpleName}", t)
            }
            loaded = true
            contextSize = ctx
            val desc = runCatching { e.nativeGetBackendDescription() }.getOrNull().orEmpty().trim()
            val backendText = "NPU · Hexagon · MobiInfer" + if (desc.isNotEmpty()) " · $desc" else ""
            Log.i("IrisMobiInfer", "loaded ${main.name} ctx=$ctx budget=${budgetMb}MB backend=$backendText")
            onProgress(1f)
            ModelDetails(
                description = "Qwen4-35B-A3B · MobiInfer Hexagon NPU",
                parameterCount = 35_000_000_000L,
                contextLength = ctx,
                trainContextLength = ctx,
                supportsThinking = true,
                supportsVision = false,
                supportsAudio = false,
                hasChatTemplate = true,
                backend = backendText,
                activeBackend = Backend.NPU,
            )
        }
    }

    override fun generate(history: List<PromptMessage>, params: SamplingConfig): Flow<GenEvent> = flow {
        val e = engine
        if (!loaded || e == null) {
            emit(GenEvent.Done(StopReason.ERROR, null, "MobiInfer 模型尚未加载"))
            return@flow
        }
        cancelled = false
        val system = history.filter { it.role == PromptMessage.SYSTEM && it.content.isNotBlank() }
            .joinToString("\n\n") { it.content }
        val turns = history.filter { it.role != PromptMessage.SYSTEM && it.content.isNotEmpty() }
        val lastUser = turns.indexOfLast { it.role == PromptMessage.USER }
        if (lastUser < 0) {
            emit(GenEvent.Done(StopReason.ERROR, null, "没有可发送的用户消息"))
            return@flow
        }
        val current = turns[lastUser].content
        val prior = turns.subList(0, lastUser)
        val maxNew = if (params.maxNewTokens > 0) params.maxNewTokens.coerceAtMost(32_768) else 2048
        val started = System.currentTimeMillis()
        var count = 0
        var reason = StopReason.END
        try {
            e.setEnableThinkingNative(!params.disableThinking)
            e.setSamplingTemperatureNative(params.temperature.coerceIn(0.1f, 1.5f))
            runCatching { e.setToolSchemasNative(null) }
            e.fullReset()
            val roles = ArrayList<String>(prior.size + 1)
            val texts = ArrayList<String>(prior.size + 1)
            if (system.isNotEmpty()) { roles.add("system"); texts.add(system) }
            prior.forEach { m ->
                roles.add(if (m.role == PromptMessage.ASSISTANT) "assistant" else "user")
                texts.add(m.content)
            }
            if (roles.isNotEmpty()) {
                val rc = e.restoreHistory(
                    roles.toTypedArray(), texts.toTypedArray(), IntArray(roles.size), emptyArray(),
                )
                if (rc != 0) throw IllegalStateException("恢复历史失败（$rc）")
            }
            if (cancelled) { emit(GenEvent.Done(StopReason.CANCELLED, null)); return@flow }
            val rc = e.processUserPrompt(current, maxNew)
            if (rc != 0) throw IllegalStateException("提交用户消息失败（$rc）：${e.lastErrorNative().orEmpty().trim()}")
            e.onPrefillProgress = null
            while (!cancelled) {
                val piece = e.generateNextToken() ?: break
                if (piece.isNotEmpty()) {
                    count++
                    emit(GenEvent.Piece(piece))
                    if (count >= maxNew) { reason = StopReason.MAX_TOKENS; break }
                }
            }
            if (cancelled) reason = StopReason.CANCELLED
        } catch (t: CancellationException) {
            runCatching { e.nativeCancelGeneration() }
            reason = StopReason.CANCELLED
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            val err = runCatching { e.lastErrorNative() }.getOrNull()?.trim().orEmpty()
            emit(GenEvent.Done(StopReason.ERROR, null, if (err.isNotEmpty()) "$msg（$err）" else msg))
            return@flow
        }
        emit(GenEvent.Done(reason, GenerationStats(generatedTokens = count, generateMs = (System.currentTimeMillis() - started).coerceAtLeast(1))))
    }.flowOn(Dispatchers.IO)

    override fun cancel() {
        cancelled = true
        runCatching { engine?.nativeCancelGeneration() }
    }

    override suspend fun resetContext() {
        if (loaded) withContext(Dispatchers.IO) { runCatching { engine?.fullReset() } }
    }

    override suspend fun unload() {
        loaded = false
        val e = engine ?: return
        withContext(Dispatchers.IO) {
            runCatching { e.nativeCancelGeneration() }
            runCatching { e.unload() }
            engine = null
        }
    }
}