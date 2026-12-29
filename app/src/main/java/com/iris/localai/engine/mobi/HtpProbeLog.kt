package com.iris.localai.engine.mobi

import android.os.Build
import java.io.File

internal data class HtpInitDecision(
    val allowHtp: Boolean,
    val probePath: String,
    val crashedFallback: Boolean,
)

/**
 * 移植自官方 MobiInfer v0.5.13 HtpProbeLog：
 * native `init()` 在 HTP 初始化/探测期间创建 `pending` 标记，正常返回后由 native 重命名为
 * `htp-probe.pending.done`；如果进程在 libcdsprpc 内原生崩溃，`pending` 会留在磁盘上，
 * 下次启动自动跳过 HTP、回退 Vulkan GPU/CPU，避免反复崩溃循环。
 */
internal class HtpProbeLog(dir: File) {
    val pending = File(dir, "htp-probe.pending")
    private val completed = File(dir, pending.name + ".done")

    fun shouldDefer(mediaTek: Boolean): Boolean = !mediaTek && pending.isFile

    fun resolveInitDecision(mediaTek: Boolean): HtpInitDecision {
        if (mediaTek) return HtpInitDecision(allowHtp = false, probePath = "", crashedFallback = false)
        if (shouldDefer(mediaTek = false)) {
            return HtpInitDecision(allowHtp = false, probePath = "", crashedFallback = true)
        }
        return HtpInitDecision(allowHtp = true, probePath = pending.absolutePath, crashedFallback = false)
    }

    fun clearInterruptedMarker(): Boolean = runCatching {
        pending.isFile && pending.delete()
    }.getOrDefault(false)
}

internal fun isMediaTekDevice(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        (Build.SOC_MANUFACTURER.equals("MediaTek", ignoreCase = true) ||
            (Build.SOC_MODEL.startsWith("MT", ignoreCase = true) &&
                Build.SOC_MODEL.getOrNull(2)?.isDigit() == true))
