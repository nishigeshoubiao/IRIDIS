package com.iris.localai.util.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.Locale

/**
 * 3.7.204/3.7.207：性能浮窗的补充读数。
 *
 * MobiInfer 引擎跑在独立的 `:mobiinfer` 进程里，主进程 /proc/self/status 统计不到它的
 * 模型权重和 NPU 缓冲；这里读取本应用所有次进程（主要是 `:mobiinfer`）的占用，并给出系统可用内存。
 *
 * 3.7.207：不再只认 `:mobiinfer` 这个名字——把 runningAppProcesses 与 /proc 枚举到的
 * 同 UID 次进程都算进来；同时把探测过程写入 [lastProbe]，导出诊断时可直接看到为什么某个值没算上。
 */
object PerfProcessProbe {
    private const val MOBI_SUFFIX = ":mobiinfer"

    @Volatile
    var lastProbe: String = "(尚未探测)"
        private set

    // 3.7.216：MobiInfer 的模型权重/NPU 共享缓冲不记在 :mobiinfer 进程 PSS 里（实测加载后系统可用内存
    // 掉约 6 GB，而进程 PSS 只有 ~200 MB）。这里在加载前记下系统可用内存，加载结束时用最大降幅作为
    // 「模型占用（估算）」显示在性能浮窗里；卸载时清空。只在加载窗口内采样，平时零开销。
    private var modelBaselineAvail: Long? = null
    private var modelOccupiedBytes: Long? = null
    private var lastModelSampleAt: Long = 0L

    @Synchronized
    fun beginModelLoad(ctx: Context) {
        modelBaselineAvail = availableMemBytes(ctx)
        modelOccupiedBytes = null
        lastModelSampleAt = 0L
    }

    @Synchronized
    fun sampleModelLoad(ctx: Context, force: Boolean = false) {
        val base = modelBaselineAvail ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastModelSampleAt < 400L) return
        lastModelSampleAt = now
        val avail = availableMemBytes(ctx) ?: return
        if (avail > base) { modelBaselineAvail = avail; return }
        val drop = base - avail
        if (drop > (modelOccupiedBytes ?: 0L)) modelOccupiedBytes = drop
    }

    @Synchronized
    fun finishModelLoad(ctx: Context) {
        sampleModelLoad(ctx, force = true)
        modelBaselineAvail = null
    }

    @Synchronized
    fun clearModelFootprint() {
        modelBaselineAvail = null
        modelOccupiedBytes = null
        lastModelSampleAt = 0L
    }

    @Synchronized
    fun modelOccupiedBytes(): Long? = modelOccupiedBytes

    fun availableMemBytes(ctx: Context): Long? = runCatching {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return@runCatching null
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem.takeIf { it > 0 }
    }.getOrNull()

    private fun readCmdline(pid: Int): String = runCatching {
        File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).trim('\u0000', ' ', '\n')
    }.getOrNull().orEmpty()

    private fun readUid(pid: Int): Int? = runCatching {
        File("/proc/$pid/status").readLines().firstOrNull { it.startsWith("Uid:") }
            ?.substringAfter("Uid:")?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()
    }.getOrNull()

    /** 本应用除主进程外的所有次进程 pid（`:mobiinfer` 等），带来源说明。 */
    private fun secondaryPids(ctx: Context, am: ActivityManager): Pair<List<Int>, String> {
        val out = LinkedHashSet<Int>()
        val notes = StringBuilder()
        val myPid = Process.myPid()
        val myUid = Process.myUid()
        runCatching {
            val procs = am.runningAppProcesses
            notes.append("runningAppProcesses=").append(procs?.joinToString(",") { "${it.pid}:${it.processName}" } ?: "null").append('\n')
            procs?.forEach { p ->
                if (p.pid != myPid && (p.processName.orEmpty().endsWith(MOBI_SUFFIX) || p.uid == myUid)) out += p.pid
            }
        }.onFailure { notes.append("runningAppProcesses 失败: ${it.javaClass.simpleName}: ${it.message}\n") }
        runCatching {
            val dirs = File("/proc").listFiles()
            notes.append("/proc 可见条目=").append(dirs?.size ?: 0).append('\n')
            dirs?.forEach { d ->
                val pid = d.name.toIntOrNull() ?: return@forEach
                if (pid == myPid || pid in out) return@forEach
                val cmd = readCmdline(pid)
                if (cmd.isEmpty()) return@forEach
                val samePkg = cmd == ctx.packageName || cmd.startsWith(ctx.packageName + ":")
                if (!samePkg) return@forEach
                val uid = readUid(pid)
                notes.append("  /proc 候选 ").append(pid).append(" cmd=").append(cmd).append(" uid=").append(uid).append('\n')
                if (uid == null || uid == myUid) out += pid
            }
        }.onFailure { notes.append("/proc 枚举失败: ${it.javaClass.simpleName}: ${it.message}\n") }
        return out.toList() to notes.toString()
    }

    private fun parsePairBytes(text: String, keyA: String, keyB: String): Long? {
        var a: Long? = null
        var b: Long? = null
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.startsWith(keyA)) a = Regex("(\\d+)").find(t.substring(keyA.length))?.value?.toLongOrNull()?.times(1024)
            else if (t.startsWith(keyB)) b = Regex("(\\d+)").find(t.substring(keyB.length))?.value?.toLongOrNull()?.times(1024)
        }
        if (a == null && b == null) return null
        return (a ?: 0L) + (b ?: 0L)
    }

    private data class PidFootprint(val value: Long?, val detail: String)

    /** 把 memoryStats 里的值换算成 kB（SDK 文档为 kB；个别底层实现给 bytes，用 summary.total-pss 对照 totalPss 校准）。 */
    private fun statKb(raw: Long?, referenceKb: Long?): Long? {
        if (raw == null || raw < 0) return null
        if (referenceKb != null && referenceKb > 0 && raw > referenceKb * 4) {
            val divided = raw / 1024
            if (divided in (referenceKb * 3 / 4)..(referenceKb * 4 / 3)) return divided
        }
        return raw
    }

    private fun footprintOfPid(am: ActivityManager, pid: Int): PidFootprint {
        val sb = StringBuilder()
        val status = runCatching { File("/proc/$pid/status").readText() }.getOrNull()
        val rss = status?.let(PerfSampler::parseFootprint)?.takeIf { it > 0 }
        if (status == null) sb.append("  status读取失败; ") else sb.append("  VmRSS+VmSwap=").append(rss ?: "—").append("; ")
        val rollup = runCatching { File("/proc/$pid/smaps_rollup").readText() }.getOrNull()
        val pssSwap = rollup?.let { parsePairBytes(it, "Pss:", "SwapPss:") }?.takeIf { it > 0 }
        sb.append("smapsPss+SwapPss=").append(pssSwap ?: "—").append("; ")
        val amInfo = runCatching { am.getProcessMemoryInfo(intArrayOf(pid)).firstOrNull() }.getOrNull()
        val pssKb = amInfo?.totalPss?.takeIf { it > 0 }?.toLong()
        // 3.7.209：Android 的 totalPss 不含被 zram 换出的部分；/proc 对次进程不可读时，
        // 必须从 memoryStats 读 summary.total-swap 补上，否则模型进程换出后只显示几百 MB。
        val stats = runCatching { amInfo?.memoryStats }.getOrNull()
        val statPssRef = stats?.get("summary.total-pss")?.trim()?.toLongOrNull()?.let { statKb(it, pssKb) }
        val swapKb = stats?.get("summary.total-swap")?.trim()?.toLongOrNull()?.let { statKb(it, statPssRef ?: pssKb) }
        val amPss = pssKb?.let { (it + (swapKb ?: 0L)) * 1024 }
        sb.append("am.totalPss=").append(pssKb?.times(1024) ?: "—")
            .append("; am.swap=").append(swapKb?.times(1024) ?: "—")
            .append("; am.total=").append(amPss ?: "—")
        return PidFootprint(listOfNotNull(rss, pssSwap, amPss).maxOrNull(), sb.toString())
    }

    fun mobiProcessFootprintBytes(ctx: Context): Long? = runCatching {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return@runCatching null
        val (pids, notes) = secondaryPids(ctx, am)
        if (pids.isEmpty()) {
            lastProbe = "未找到次进程; " + notes.trim().replace("\n", " | ")
            return@runCatching null
        }
        var total = 0L
        var found = false
        val details = StringBuilder()
        for (pid in pids) {
            val fp = footprintOfPid(am, pid)
            details.append(pid).append("(").append(readCmdline(pid)).append("): ").append(fp.detail).append(" => ").append(fp.value ?: "—").append("; ")
            if (fp.value != null && fp.value > 0) { total += fp.value; found = true }
        }
        lastProbe = "pids=$pids; $details"
        if (!found) null else total
    }.getOrNull()

    /** 给「导出日志 / 内存诊断」用的完整快照，包含探测细节，便于直接定位为什么某个值没算上。 */
    fun diagnose(ctx: Context): String {
        val sb = StringBuilder()
        val am = ctx.getSystemService(ActivityManager::class.java)
        if (am == null) { sb.append("ActivityManager=null\n"); return sb.toString() }
        val (pids, notes) = secondaryPids(ctx, am)
        val main = runCatching { PerfSampler().sample() }.getOrNull()
        val mobi = mobiProcessFootprintBytes(ctx)
        val sys = runCatching { ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) } }.getOrNull()
        val avail = sys?.availMem?.takeIf { it > 0 }
        val total = PerfSampler.combinedMemoryBytes(main?.rssBytes, mobi)
        sb.append("\n---------- 当前进程/内存探测 ----------\n")
        sb.append("合计=").append(bytes(total)).append(" 主进程=").append(bytes(main?.rssBytes))
            .append(" 次进程合计=").append(bytes(mobi)).append(" 系统总内存=").append(bytes(sys?.totalMem?.takeIf { it > 0 }))
            .append(" 系统可用=").append(bytes(avail)).append('\n')
        sb.append("探测到的次进程 pid=").append(pids).append('\n')
        sb.append(notes)
        for (pid in pids) {
            val fp = footprintOfPid(am, pid)
            sb.append("pid=").append(pid).append(" cmd=").append(readCmdline(pid)).append('\n')
            sb.append(fp.detail).append(" => ").append(fp.value ?: "—").append('\n')
            val lines = runCatching { File("/proc/$pid/status").readLines() }.getOrNull()
            if (lines != null) {
                sb.append("  status: ").append(lines.filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") || it.startsWith("VmSwap:") || it.startsWith("RssAnon:") || it.startsWith("RssFile:") || it.startsWith("Threads:") }.joinToString(" | ")).append('\n')
            } else {
                sb.append("  status: 无法读取 /proc/$pid/status（系统限制）\n")
            }
        }
        sb.append("最近一次浮窗探测: ").append(lastProbe).append('\n')
        return sb.toString()
    }

    private fun bytes(v: Long?): String = when {
        v == null -> "—"
        v >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", v / 1073741824.0)
        else -> String.format(Locale.US, "%.1f MB", v / 1048576.0)
    }
}
