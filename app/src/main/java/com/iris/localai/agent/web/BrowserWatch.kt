package com.iris.localai.agent.web

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.ui.MainActivity
import com.iris.localai.ui.QuickNav
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 3.7.43/3.7.45：智能体操控内置浏览器时的「观看」入口 + 浏览器下载进度通知。
 *
 * - 每次 browser 工具动作都会刷新一条低打扰的常驻通知，点一下直接打开正在被操控的浏览器页；
 * - [driving] 为 true 时聊天页的「观看」胶囊会高亮；最后一次动作 3 分钟后自动恢复；
 * - 下载时显示进度条（百分比 + 已下载/总大小），完成/失败后更新文字。
 */
object BrowserWatch {
    private const val CHANNEL = "iris_browser_watch"
    private const val NOTIFICATION_ID = 7431
    private const val DOWNLOAD_ID = 7432
    private const val HIDE_DELAY_MS = 3 * 60_000L
    private const val PENDING_CODE = 7431

    private val handler = Handler(Looper.getMainLooper())
    private val hideTask = Runnable { hide(appContext) }
    @Volatile private var appContext: Context? = null

    private val _driving = MutableStateFlow(false)
    /** true while the agent is driving the browser (or a download is running). */
    val driving: StateFlow<Boolean> = _driving.asStateFlow()

    private fun pending(ctx: Context): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(QuickNav.EXTRA, QuickNav.BROWSER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(ctx, PENDING_CODE, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun channel(ctx: Context): NotificationManager? {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return null
        runCatching { nm.createNotificationChannel(NotificationChannel(CHANNEL, I18n.s(R.string.v3743_watch_channel), NotificationManager.IMPORTANCE_LOW)) }
        return nm
    }

    /** Shows / refreshes the watch notification; safe to call from any thread. */
    fun show(context: Context, url: String) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        _driving.value = true
        handler.post {
            runCatching {
                val nm = channel(ctx) ?: return@runCatching
                val host = runCatching { java.net.URI(url).host }.getOrNull()?.removePrefix("www.") ?: url.take(60)
                val n = NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_iris)
                    .setContentTitle(I18n.s(R.string.v3743_watch_title))
                    .setContentText(host)
                    .setContentIntent(pending(ctx))
                    .addAction(0, I18n.s(R.string.v3743_watch_action), pending(ctx))
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build()
                nm.notify(NOTIFICATION_ID, n)
                handler.removeCallbacks(hideTask)
                handler.postDelayed(hideTask, HIDE_DELAY_MS)
            }
        }
    }

    /** 3.7.45: live download progress notification (progress bar + bytes), updated from the download thread. */
    fun download(context: Context, name: String, done: Long, total: Long, state: String, error: String = "") {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        if (state == "running") _driving.value = true
        handler.post {
            runCatching {
                val nm = channel(ctx) ?: return@runCatching
                val pct = when { state == "done" -> 100; total > 0 -> ((done * 100) / total).toInt().coerceIn(0, 100); else -> 0 }
                fun mb(n: Long): String = when {
                    n >= 1L shl 20 -> String.format(java.util.Locale.US, "%.2f MB", n / 1048576.0)
                    n >= 1024 -> String.format(java.util.Locale.US, "%.1f KB", n / 1024.0)
                    else -> "$n B"
                }
                val text = when (state) {
                    "done" -> "已下载完成：Download/IRIDIS/downloads/$name（${mb(done)}）"
                    "failed" -> "下载失败：$name（${error.ifBlank { "网络错误" }}）"
                    else -> buildString {
                        append(pct).append("%  ").append(mb(done))
                        if (total > 0) append(" / ").append(mb(total))
                    }
                }
                val b = NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_iris)
                    .setContentTitle(when (state) { "done" -> "浏览器下载完成"; "failed" -> "浏览器下载失败"; else -> "正在下载 $name" })
                    .setContentText(text)
                    .setContentIntent(pending(ctx))
                    .addAction(0, I18n.s(R.string.v3743_watch_action), pending(ctx))
                    .setOnlyAlertOnce(true)
                    .setOngoing(state == "running")
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                if (state == "running") {
                    if (total > 0) b.setProgress(100, pct, false) else b.setProgress(0, 0, true)
                }
                nm.notify(DOWNLOAD_ID, b.build())
                if (state != "running") {
                    handler.removeCallbacks(hideTask)
                    handler.postDelayed(hideTask, HIDE_DELAY_MS)
                }
            }
        }
    }

    fun hide(context: Context?) {
        val ctx = (context ?: appContext) ?: return
        _driving.value = false
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}
