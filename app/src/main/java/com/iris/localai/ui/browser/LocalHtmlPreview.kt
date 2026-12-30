package com.iris.localai.ui.browser

import android.content.Context
import com.iris.localai.IrisApp
import com.iris.localai.agent.web.LocalPreviewServer
import com.iris.localai.ui.markdown.ThreeAssets
import java.io.File

/**
 * 3.7.195：聊天文件面板 / 文件页里的本地 HTML 直接用内置浏览器 + LocalPreviewServer 打开。
 * 以前走 ACTION_VIEW + content:// 交给外部浏览器，既不走内置 importmap 修复，也会把原文件
 * 末尾的 TEST 调试 canvas 当主画面显示出来。
 *
 * 3.7.198：打开/分享/用其他应用打开已有 HTML 时，App 顺手把原文件整理成外部浏览器也能直接
 * 打开的版本（importmap 前置到 head、删 TEST、iridis.local → 公网 CDN、补 viewport），
 * 已经做好的旧文件不用让模型重写一遍。
 */
object LocalHtmlPreview {
    fun isHtml(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in setOf("html", "htm", "xhtml")

    /** 把 [file] 原文件规范化为可被外部浏览器直接打开的 HTML；有改写返回 true。 */
    fun ensureStandalone(file: File): Boolean {
        if (!isHtml(file.name) || !file.isFile || !file.canWrite()) return false
        return runCatching {
            val html = file.readText(Charsets.UTF_8)
            val fixed = ThreeAssets.standalone(html) ?: return false
            file.writeText(fixed, Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }

    fun open(context: Context, file: File): Boolean {
        if (!file.isFile) return false
        val app = context.applicationContext as? IrisApp ?: return false
        return runCatching {
            val root = runCatching { app.container.agent.workspace.value.root }.getOrNull()
            val url = LocalPreviewServer.urlFor(file, root)
            BrowserViewer.openFull()
            Thread({
                runCatching { ensureStandalone(file) }
                runCatching { app.container.agent.browser.open(url) }
            }, "iris-open-local-html").apply { isDaemon = true; start() }
            true
        }.getOrDefault(false)
    }
}
