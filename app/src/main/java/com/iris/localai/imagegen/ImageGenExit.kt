package com.iris.localai.imagegen

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/** 3.7.124: 查 `:imagegen` 子进程真正被系统结束/崩溃的原因，避免只报笼统的「可能内存不足」。 */
object ImageGenExit {
    fun describe(context: Context, sinceMs: Long): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val infos = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 12)
        }.getOrNull().orEmpty()
        val info = infos
            .filter { it.processName?.endsWith(":imagegen") == true && it.timestamp >= sinceMs - 1000L }
            .maxByOrNull { it.timestamp } ?: return null
        return when (info.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足，被系统结束"
            ApplicationExitInfo.REASON_SIGNALED ->
                if (info.status == 9) "被系统强制结束（多半是内存不足）" else "收到信号 ${info.status}（原生崩溃）"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生库崩溃（NPU/驱动）"
            ApplicationExitInfo.REASON_CRASH -> "程序异常退出"
            ApplicationExitInfo.REASON_ANR -> "无响应 (ANR)"
            else -> info.description?.takeIf { it.isNotBlank() } ?: "退出原因 ${info.reason}"
        }
    }
}
