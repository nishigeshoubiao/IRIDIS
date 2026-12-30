package com.iris.localai.v37

import com.iris.localai.agent.web.LocalPreviewServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.197：本地预览注入响应式视口，不再被强制成 1280 桌面视口。 */
class V3070197Test {
    @Test fun localPreviewGetsResponsiveViewportBeforeScripts() {
        val raw = """
            <!DOCTYPE html><html><head>
            <meta name="viewport" content="width=1280">
            <script type="module">import * as THREE from 'three';</script>
            </head><body></body></html>
        """.trimIndent().toByteArray()
        val out = String(LocalPreviewServer.hookHtml(raw), Charsets.UTF_8)
        assertTrue(out.contains("width=device-width"))
        assertFalse(out.contains("width=1280"))
        assertEquals(1, Regex("<meta[^>]*name=[\"']?viewport").findAll(out).count())
        assertTrue(out.indexOf("width=device-width") < out.indexOf("<script"))
    }

    @Test fun detectsOnlyLoopbackPreviewUrls() {
        assertTrue(LocalPreviewServer.isLocalPreviewUrl("http://127.0.0.1:42349/index.html"))
        assertTrue(LocalPreviewServer.isLocalPreviewUrl("http://localhost:42349/a/b.html"))
        assertFalse(LocalPreviewServer.isLocalPreviewUrl("https://example.com/index.html"))
        assertFalse(LocalPreviewServer.isLocalPreviewUrl(null))
    }
}
