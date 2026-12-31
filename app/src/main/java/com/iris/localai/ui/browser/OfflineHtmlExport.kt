package com.iris.localai.ui.browser

import android.content.Context
import com.iris.localai.ui.markdown.ThreeAssets
import java.io.File

/**
 * 3.7.199：给外部浏览器的完全离线单文件副本。
 * 原工作区文件保持干净的「公网 CDN 独立 HTML」便于后续模型编辑；分享/用其他应用打开/导出时，
 * 在 cacheDir/shared/offline 生成一份把 three 与用到的 addons 内联为 data: URL 的单文件，
 * 外部浏览器断网（file:// 或 content://）也能直接打开。
 */
object OfflineHtmlExport {
    fun ensureStandalone(context: Context, file: File): File? {
        if (!LocalHtmlPreview.isHtml(file.name) || !file.isFile) return null
        return runCatching {
            val html = file.readText(Charsets.UTF_8)
            val offline = runCatching { standalone(context, html) }.getOrNull() ?: html
            val dir = File(context.cacheDir, "shared/offline").apply { mkdirs() }
            val out = File(dir, file.name)
            out.writeText(offline, Charsets.UTF_8)
            out
        }.getOrNull()
    }

    private fun standalone(context: Context, html: String): String? =
        ThreeAssets.standaloneOffline(html) { path ->
            context.assets.open("three/$path").use { it.readBytes() }
        } ?: html
}
