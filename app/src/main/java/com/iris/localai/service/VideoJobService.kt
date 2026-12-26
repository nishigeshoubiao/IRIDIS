package com.iris.localai.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.iris.localai.R
import com.iris.localai.ui.MainActivity

/**
 * 3.7.120：AI 视频直接生成期间的前台保活服务（Wan 2.2 / MiniMax H3 都在 :imagegen 进程里跑，主进程靠它避免被后台回收）。
 * 只在一段视频生成期间存在；完成或取消后由 VideoGenViewModel 停止。
 */
class VideoJobService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "AI 视频生成", NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iris:videogen")
            .apply { setReferenceCounted(false); acquire(60 * 60_000L) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_iris)
            .setContentTitle("正在生成 AI 视频")
            .setContentText("视频模型正在本地运行，完成后可在 AI 视频页查看")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        try {
            ServiceCompat.startForeground(this, ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (_: Throwable) {
            // 后台启动受限时照常生成，不强退
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "video_gen_job"
        private const val ID = 2103

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, VideoJobService::class.java)) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VideoJobService::class.java)) }
        }
    }
}
