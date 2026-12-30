package com.iris.localai.util

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.delay
import java.io.File

/**
 * 3.7.189：MobiInfer 预填充内存不足（官方 MoE 保护）时，真正释放 IRIDIS 自己能回收的内存，
 * 而不是只在服务进程里空等重试。只清理可重建的图片缓存、隐藏的后台 WebView 并触发 GC；
 * 不卸载模型、不杀其他应用，也不降低官方 512 MiB 安全下限。
 */
object MemoryRelief {
    /** 系统 MemAvailable（MiB），与官方预填充保护读取同一份 /proc/meminfo；未知返回 -1。 */
    fun availableMiB(): Int = runCatching {
        File("/proc/meminfo").readLines().firstOrNull { it.startsWith("MemAvailable:") }
            ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.div(1024L)?.toInt() ?: -1
    }.getOrDefault(-1)

    /** 只清理可重建的缓存；不清对话、不卸载模型。 */
    fun clearAppCaches() {
        runCatching { com.iris.localai.ui.markdown.ChatImageLoader.clearMemory() }
        runCatching { com.iris.localai.ui.chat.InAppPhotos.clearMemory() }
        runCatching { com.iris.localai.ui.markdown.MarkdownCache.clearMemory() }
        runCatching { Runtime.getRuntime().gc() }
    }

    /**
     * 主进程收到预填充内存保护错误后的急救：清缓存 + 释放聊天内嵌 HTML/GenUI 预览 WebView
     * + 销毁后台隐藏的浏览器 WebView（保留恢复地址）+ GC。
     */
    fun releaseForNpuRetry(context: Context) {
        WebViewMemoryGate.requestInlineRelease()
        clearAppCaches()
        runCatching {
            val app = context.applicationContext as? com.iris.localai.IrisApp
            app?.container?.agent?.browser?.releaseMemoryForModel(
                thresholdMiB = Long.MAX_VALUE, targetMiB = 0L, waitMs = 0L,
            )
        }
        clearAppCaches()
    }

    /** 等待系统可用内存回到 targetMiB 以上（最多 timeoutMs）；返回最后读到的值。 */
    suspend fun awaitAvailableMiB(targetMiB: Int, timeoutMs: Long): Int {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)
        var now = availableMiB()
        while (now >= 0 && now < targetMiB && SystemClock.elapsedRealtime() < deadline) {
            delay(150L)
            now = availableMiB()
        }
        return now
    }
}
