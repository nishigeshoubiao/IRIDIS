package com.iris.localai.util.diagnostics

import com.iris.localai.util.*
import com.iris.localai.util.io.*
import com.iris.localai.util.streaming.*
import com.iris.localai.util.thinking.*
import java.io.File

/**
 * Readings for the in-chat performance overlay. Everything is read from this process's own
 * /proc files, which every app may read. GPU load is device-wide and only available where the
 * kernel exposes kgsl to apps; when it is not readable the value is null and the overlay hides it
 * (never a guess). NPU load is not readable at all and is not shown.
 *
 * 3.2.5 vc334：内存 = VmRSS + VmSwap。推理引擎就在本进程（llama.cpp 经 JNI），但内存吃紧时
 * HyperOS「内存扩展」/ zram 会把模型权重（匿名内存）换出，VmRSS 就只剩几百 MB（实测 9 GB 模型显示 237 MB）；
 * 换出的部分仍是这个模型占着的内存，算进去才是真实占用。分项（匿名 / 文件 / 换出）只写 logcat。
 */
class PerfSampler(
    private val cores: Int = Runtime.getRuntime().availableProcessors(),
    private val cpuTimeMs: () -> Long = { android.os.Process.getElapsedCpuTime() },
    private val readText: (String) -> String? = { p -> runCatching { File(p).readText() }.getOrNull() },
    /** 3.7.204：`:mobiinfer` 独立进程的模型/推理内存；没运行时返回 null。 */
    private val mobiFootprint: () -> Long? = { null },
    /** 3.7.204：系统当前可用内存（ActivityManager.MemoryInfo.availMem）。 */
    private val availableMem: () -> Long? = { null },
    /** 3.7.216：模型加载前后系统可用内存的最大降幅（估算的模型/NPU 占用）。 */
    private val modelMemory: () -> Long? = { null },
) {
    data class Reading(
        val cpuPercent: Float?,
        /** 主进程内存占用：VmRSS + VmSwap（overlay 的主进程数值）。 */
        val rssBytes: Long?,
        val gpuPercent: Int?,
        val anonBytes: Long? = null,
        val fileBytes: Long? = null,
        val swapBytes: Long? = null,
        /** 3.7.204：`:mobiinfer` 进程的模型/推理内存（主进程 RSS 不包含它）。 */
        val mobiRssBytes: Long? = null,
        /** 3.7.204：系统可用内存。 */
        val availMemBytes: Long? = null,
        /** 3.7.216：模型加载造成的内存占用估算（系统可用内存降幅）。 */
        val modelBytes: Long? = null,
    )

    private var lastCpu = -1L
    private var lastWall = 0L
    private var gpuReadable: Boolean? = null

    fun sample(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Reading {
        val cpu = cpuTimeMs()
        val pct = if (lastCpu >= 0 && nowMs > lastWall) cpuPercent(cpu - lastCpu, nowMs - lastWall, cores) else null
        lastCpu = cpu; lastWall = nowMs
        val st = readText("/proc/self/status")
        return Reading(
            pct, st?.let(::parseFootprint), gpu(),
            anonBytes = st?.let { parseStatusBytes(it, "RssAnon:") },
            fileBytes = st?.let { parseStatusBytes(it, "RssFile:") },
            swapBytes = st?.let { parseStatusBytes(it, "VmSwap:") },
            mobiRssBytes = runCatching { mobiFootprint() }.getOrNull(),
            availMemBytes = runCatching { availableMem() }.getOrNull(),
            modelBytes = runCatching { modelMemory() }.getOrNull(),
        )
    }

    private fun gpu(): Int? {
        if (gpuReadable == false) return null
        val v = readText(GPU_BUSY_PERCENT)?.let(::parseGpuPercent) ?: readText(GPU_BUSY)?.let(::parseGpuBusy)
        if (gpuReadable == null) gpuReadable = v != null // checked once: permission does not change
        return v
    }

    companion object {
        const val GPU_BUSY_PERCENT = "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage"
        const val GPU_BUSY = "/sys/class/kgsl/kgsl-3d0/gpubusy"

        /** App CPU use as a share of the whole CPU (all cores = 100 %). */
        fun cpuPercent(cpuDeltaMs: Long, wallDeltaMs: Long, cores: Int): Float? {
            if (wallDeltaMs <= 0 || cores <= 0 || cpuDeltaMs < 0) return null
            return (cpuDeltaMs.toFloat() * 100f / (wallDeltaMs * cores)).coerceIn(0f, 100f)
        }

        /** "VmRSS:   123456 kB" → bytes. */
        fun parseVmRss(status: String): Long? = parseStatusBytes(status, "VmRSS:")

        /** 任一 /proc/…/status 的 kB 行 → bytes；没有这一行返回 null。 */
        fun parseStatusBytes(status: String, key: String): Long? = status.lineSequence()
            .firstOrNull { it.startsWith(key) }
            ?.let { Regex("(\\d+)").find(it.substring(key.length))?.value?.toLongOrNull() }
            ?.times(1024)

        /** 3.2.5 vc334：进程真实内存占用 = VmRSS + VmSwap（没有 VmSwap 行按 0）；没有 VmRSS 返回 null。 */
        fun parseFootprint(status: String): Long? =
            parseVmRss(status)?.let { it + (parseStatusBytes(status, "VmSwap:") ?: 0L) }

        /**
         * 3.7.205：性能浮窗的一行「内存」= 主进程占用 + 独立 :mobiinfer 进程占用。
         * 不把「系统可用」算进来（那是空闲内存，不是本应用的占用）。两者都读不到才返回 null。
         */
        fun combinedMemoryBytes(mainBytes: Long?, mobiBytes: Long?): Long? {
            val main = mainBytes?.takeIf { it >= 0 }
            val mobi = mobiBytes?.takeIf { it >= 0 }
            if (main == null && mobi == null) return null
            return (main ?: 0L) + (mobi ?: 0L)
        }

        /** "37 %" or "37" → 37. */
        fun parseGpuPercent(text: String): Int? =
            Regex("^\\s*(\\d{1,3})").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..100 }

        /** kgsl gpubusy: "busy total" counters for the last window → percent. */
        fun parseGpuBusy(text: String): Int? {
            val n = text.trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
            if (n.size < 2 || n[1] <= 0) return null
            return ((n[0] * 100) / n[1]).toInt().coerceIn(0, 100)
        }
    }
}

/** Characters per second over a sliding window (overlay speed; unit-tested). */
class RateWindow(private val windowMs: Long = 2_000) {
    private val times = ArrayDeque<Long>()
    private val counts = ArrayDeque<Int>()

    fun add(nowMs: Long, totalChars: Int) {
        times.addLast(nowMs); counts.addLast(totalChars)
        while (times.size > 2 && nowMs - times.first() > windowMs) { times.removeFirst(); counts.removeFirst() }
    }

    fun perSecond(): Float? {
        if (times.size < 2) return null
        val dt = times.last() - times.first()
        if (dt < 300) return null
        return ((counts.last() - counts.first()).coerceAtLeast(0) * 1000f / dt)
    }

    fun clear() { times.clear(); counts.clear() }
}
