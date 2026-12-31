package com.iris.localai.util.diagnostics

import android.content.Context
import android.os.Process
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 3.7.207：应用内资源诊断缓存。性能浮窗的每 10 秒内存样本、:mobiinfer 进程探测结果都会记到这里，
 * 设置 › 诊断 ›「导出日志 / 导出内存诊断」直接带出，不用连 adb 抓 logcat。
 */
object PerfDiag {
    private const val MAX_SAMPLES = 240
    private val ring = ArrayDeque<String>()

    @Synchronized
    fun record(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        ring.addLast("$stamp $line")
        while (ring.size > MAX_SAMPLES) ring.removeFirst()
    }

    @Synchronized
    fun samplesText(): String {
        if (ring.isEmpty()) return "(本次运行还没有采样记录；打开一次生成性能浮窗或等待 10 秒即可产生样本)\n"
        return ring.joinToString("\n") + "\n"
    }

    private fun gb(v: Long?): String = when {
        v == null -> "—"
        v >= 1L shl 30 -> String.format(Locale.US, "%.2f GB (%d B)", v / 1073741824.0, v)
        else -> String.format(Locale.US, "%.1f MB (%d B)", v / 1048576.0, v)
    }

    /** 完整资源诊断：当前内存 + 进程探测详情 + 最近采样。全部在应用内生成，不依赖 adb/READ_LOGS。 */
    fun report(ctx: Context?): String {
        val sb = StringBuilder()
        sb.append("========== IRIDIS 资源/内存诊断 ==========\n")
        sb.append("时间: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append('\n')
        sb.append("版本: ").append(com.iris.localai.BuildConfig.VERSION_NAME)
            .append(" (").append(com.iris.localai.BuildConfig.VERSION_CODE).append(")\n")
        sb.append("设备: Android ").append(android.os.Build.VERSION.RELEASE)
            .append(" · ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL).append('\n')
        sb.append("uid=").append(Process.myUid()).append(" mainPid=").append(Process.myPid()).append('\n')
        val main = runCatching { PerfSampler().sample() }.getOrNull()
        sb.append("主进程: rss=").append(gb(main?.rssBytes)).append(" anon=").append(gb(main?.anonBytes))
            .append(" file=").append(gb(main?.fileBytes)).append(" swap=").append(gb(main?.swapBytes)).append('\n')
        if (ctx != null) {
            sb.append(runCatching { PerfProcessProbe.diagnose(ctx.applicationContext) }.getOrElse { "进程探测失败: ${it.javaClass.simpleName}: ${it.message}\n" })
        } else sb.append("(无 Context，跳过进程探测)\n")
        sb.append("\n---------- 最近资源采样（应用内缓存，每 10 秒一条） ----------\n")
        sb.append(samplesText())
        return sb.toString()
    }
}
