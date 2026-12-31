package com.iris.localai.engine.mobi

import android.content.Context
import android.util.Log
import com.iris.localai.util.io.HttpDownload
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * MobiInfer v0.5.16.1「无限制模式」—— Hexagon NPU MoE residual projection adapter。
 *
 * 只对官方适配的四个模型家族生效（Qwen4 / Qwen3.5 / MiniCPM5 / MiniCPM-V 4.7）。
 * 适配器很小（约 0.45–1.3 MB），默认关闭，开启后首次加载模型时按需从魔搭 ModelScope 下载
 * （Qwen4 另有 HuggingFace 备用源），下载后严格校验字节数与 SHA-256，再由
 * LlamaEngine.setResidualProjectionNative(path, scale) 在 model load 之前交给原生库。
 */
object MobiResidual {
    private const val TAG = "IrisMobiInfer"

    data class Spec(
        val family: String,
        val folder: String,
        val repo: String,
        val bytes: Long,
        val sha256: String,
        val scale: Float,
        val fallbackUrl: String? = null,
    ) {
        val urls: List<String>
            get() = buildList {
                add("https://modelscope.cn/models/$repo/resolve/master/edit.safetensors")
                fallbackUrl?.let(::add)
            }
    }

    val QWEN4 = Spec(
        family = "Qwen4-35B-A3B", folder = "Qwen4",
        repo = "fengerhu1/Qwen4-35B-A3B-residual-adapter",
        bytes = 1_297_912L,
        sha256 = "e21d8173df3f732ae308ce8fbcee6bdf97f51701817b956d5c45ad21a009ce91",
        scale = 1.0f,
        fallbackUrl = "https://huggingface.co/OpenUncensored/Qwen4-35B-A3B-Uncensored/resolve/main/edit.safetensors",
    )
    val QWEN35 = Spec(
        family = "Qwen3.5-35B-A3B", folder = "Qwen35",
        repo = "fengerhu1/Qwen3.5-35B-A3B-residual-adapter",
        bytes = 605_224L,
        sha256 = "998406535865b98ef6734d498c588886455bf9ac6fd57a2ab50b7f0b4d490409",
        scale = 1.5f,
    )
    val MINICPM5 = Spec(
        family = "MiniCPM5-15B-A2.5B", folder = "MiniCPM5",
        repo = "fengerhu1/MiniCPM5-15B-A2.5B-residual-adapter",
        bytes = 453_952L,
        sha256 = "9c9e343af044737fd521924010a5bab314bef6942c62bff2603fb539e42a83dd",
        scale = 1.0f,
    )
    val MINICPM_V47 = Spec(
        family = "MiniCPM-V-4.7 35B-A3B", folder = "MiniCPM-V-4.7",
        repo = "fengerhu1/MiniCPM-V-4.7-35B-A3B-residual-adapter",
        bytes = 605_232L,
        sha256 = "466fb0efe496eb3ba1249629eca6576f9843f9363be6ee0abbdc31abead1f742",
        scale = 1.5f,
    )

    val ALL: List<Spec> = listOf(QWEN4, QWEN35, MINICPM5, MINICPM_V47)

    fun specForFamily(family: String): Spec? =
        ALL.firstOrNull { it.family.equals(family.trim(), ignoreCase = true) || family.trim().startsWith(it.family, ignoreCase = true) }

    fun adapterFile(context: Context, spec: Spec): File =
        File(context.filesDir, "models/shared/${spec.folder}-residual-adapter/edit.safetensors")

    fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 文件存在、大小精确且 SHA-256 匹配。 */
    fun isReady(context: Context, spec: Spec): Boolean {
        val f = adapterFile(context, spec)
        if (!f.isFile || f.length() != spec.bytes) return false
        return runCatching { sha256Of(f).equals(spec.sha256, ignoreCase = true) }.getOrDefault(false)
    }

    /**
     * 确保适配器已下载且通过校验；支持 ModelScope 主源 + 可选备用源、失败清理 `.part` 后重试。
     * 阻塞调用，必须在后台线程执行。
     */
    @Throws(IOException::class)
    fun ensureDownloaded(context: Context, spec: Spec, onProgress: (Float) -> Unit = {}): File {
        val target = adapterFile(context, spec)
        if (isReady(context, spec)) {
            onProgress(1f)
            return target
        }
        target.parentFile?.mkdirs()
        if (target.exists()) target.delete()
        var lastErr: Throwable? = null
        for (round in 0 until 2) {
            for (url in spec.urls) {
                try {
                    runBlocking {
                        HttpDownload.fetchOnce(url, target, spec.bytes, spec.sha256) { done ->
                            if (spec.bytes > 0) onProgress((done.toFloat() / spec.bytes).coerceIn(0f, 1f))
                        }
                    }
                    if (isReady(context, spec)) {
                        Log.i(TAG, "residual adapter ready: ${spec.family} -> ${target.length()} bytes")
                        return target
                    }
                    lastErr = IOException("SHA-256 mismatch after download")
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "residual adapter download failed (${spec.family}, round=$round, ${url.substringBefore("?")}): ${t.message}")
                    runCatching { HttpDownload.partFile(target).delete() }
                    runCatching { if (target.exists() && !isReady(context, spec)) target.delete() }
                }
            }
        }
        throw IOException("无限制适配器下载失败：${lastErr?.message ?: "未知错误"}", lastErr)
    }

    sealed interface Outcome {
        data object Disabled : Outcome
        data class Applied(val spec: Spec) : Outcome
        data class Unsupported(val family: String) : Outcome
        data class Failed(val spec: Spec, val reason: String) : Outcome
    }

    /**
     * 在 native load() 之前同步 residual projection 状态。
     * 失败不阻止模型正常加载：返回 [Outcome.Failed]，调用方在界面/说明里提示即可。
     */
    fun syncBeforeLoad(
        context: Context,
        engine: com.mobiinfer.demo.LlamaEngine,
        family: String,
        enabled: Boolean,
        onProgress: (Float) -> Unit = {},
    ): Outcome {
        if (!enabled) {
            runCatching { engine.setResidualProjectionNative("", 0f) }
            return Outcome.Disabled
        }
        val spec = specForFamily(family) ?: run {
            runCatching { engine.setResidualProjectionNative("", 0f) }
            return Outcome.Unsupported(family)
        }
        return try {
            val f = ensureDownloaded(context, spec, onProgress)
            val rc = engine.setResidualProjectionNative(f.absolutePath, spec.scale)
            if (rc == 0) {
                Log.i(TAG, "uncensored adapter applied: family=${spec.family} scale=${spec.scale}")
                Outcome.Applied(spec)
            } else {
                runCatching { engine.setResidualProjectionNative("", 0f) }
                Log.w(TAG, "setResidualProjectionNative rejected adapter rc=$rc")
                Outcome.Failed(spec, "原生库拒绝适配器（返回 $rc）")
            }
        } catch (t: Throwable) {
            runCatching { engine.setResidualProjectionNative("", 0f) }
            Log.w(TAG, "uncensored adapter failed: ${t.message}")
            Outcome.Failed(spec, t.message ?: t.javaClass.simpleName)
        }
    }
}
