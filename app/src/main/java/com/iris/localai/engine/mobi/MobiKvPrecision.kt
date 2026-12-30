package com.iris.localai.engine.mobi

import java.io.File

/**
 * 3.7.187（MobiInfer v0.5.14）：KV Cache 量化精度选择。
 * 官方 App 把选择写到 `<cache_dir>/kv_cache_type.pref`（"f16" / "q8_0" / "tq4_0"），
 * 原生 MoE / dense runtime 在下次加载模型时读取；删除该文件即恢复官方自动策略
 * （短对话 F16，长上下文自动 Q8_0；DFlash/DSpark 草稿 KV 保持自己的策略）。
 *
 * 只负责配置归一化/落盘，纯 JVM 可测。
 */
object MobiKvPrecision {
    const val AUTO = "auto"
    const val F16 = "f16"
    const val Q8_0 = "q8_0"
    const val TQ4_0 = "tq4_0"
    const val PREF_FILE = "kv_cache_type.pref"

    fun normalize(raw: String?): String = when (raw?.trim()?.lowercase()) {
        F16 -> F16
        Q8_0 -> Q8_0
        TQ4_0 -> TQ4_0
        else -> AUTO
    }

    /** UI 分段顺序：自动 / F16 / Q8_0 / TQ4_0。 */
    fun fromSegment(index: Int): String = when (index) {
        1 -> F16
        2 -> Q8_0
        3 -> TQ4_0
        else -> AUTO
    }

    fun segmentIndex(mode: String?): Int = when (normalize(mode)) {
        F16 -> 1
        Q8_0 -> 2
        TQ4_0 -> 3
        else -> 0
    }

    /** 与官方 ModelPrefsStore.syncKvCachePrecisionPrefFile 完全一致：auto 删除文件，其它写纯文本。 */
    fun syncPrefFile(cacheDir: File, mode: String?) {
        val normalized = normalize(mode)
        val target = File(cacheDir, PREF_FILE)
        try {
            if (normalized == AUTO) {
                if (target.exists()) target.delete()
                return
            }
            cacheDir.mkdirs()
            val tmp = File(cacheDir, "$PREF_FILE.tmp")
            tmp.writeText(normalized, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(normalized, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            // 非致命：原生层会回退到内置自动策略。
        }
    }
}