package com.iris.localai.v37

import com.iris.localai.ui.markdown.ThreeAssets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.198：收尾自动整理原 HTML，外部浏览器可直接打开（importmap 前置、TEST 删除、公网 CDN）。 */
class V3070198Test {
    private val broken = """
        <!DOCTYPE html><html lang="zh-CN"><head>
        <meta charset="UTF-8">
        <meta name="viewport" content="width=device-width, initial-scale=1.0">
        <title>雨夜便利店街角 · Three.js</title>
        </head><body>
        <script type="module">import * as THREE from 'three'; console.log(THREE.REVISION);</script>
        <script type="importmap">{"imports":{"three":"https://iridis.local/three/build/three.module.js"}}</script>
        <script type="module">console.log('TEST RENDER OK');</script>
        </body></html>
    """.trimIndent()

    @Test fun fixesLateMapAndTestScriptForExternalBrowser() {
        val fixed = ThreeAssets.standalone(broken)
        assertNotNull(fixed)
        fixed!!
        assertTrue(fixed.contains("width=device-width"))
        assertEquals(1, Regex("<meta[^>]*name=[\"']?viewport").findAll(fixed).count())
        assertFalse(fixed.contains("TEST RENDER OK"))
        assertFalse(fixed.contains("iridis.local"))
        assertTrue(fixed.contains("https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js"))
        assertTrue(fixed.indexOf("type=\"importmap\"") < fixed.indexOf("type=\"module\""))
        // 幂等：第二遍不再改写。
        assertNull(ThreeAssets.standalone(fixed))
    }

    @Test fun addsPublicImportMapAndViewportWhenMissing() {
        val raw = "<!DOCTYPE html><html><head><title>x</title></head><body><script type=\"module\">import * as THREE from 'three';</script></body></html>"
        val fixed = ThreeAssets.standalone(raw)!!
        assertTrue(fixed.contains("type=\"importmap\""))
        assertTrue(fixed.contains("three/addons/"))
        assertTrue(fixed.contains("width=device-width"))
        assertTrue(fixed.indexOf("type=\"importmap\"") < fixed.indexOf("type=\"module\""))
        assertTrue(fixed.indexOf("width=device-width") < fixed.indexOf("type=\"module\""))
        assertNull(ThreeAssets.standalone(fixed))
    }

    @Test fun keepsValidHeadImportMapButNormalizesLocalUrls() {
        val raw = """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width"><script type="importmap">{"imports":{"three":"https://iridis.local/three/build/three.module.js","three/addons/":"https://iridis.local/three/examples/jsm/"}}</script></head><body><script type="module">import * as THREE from 'three';</script></body></html>"""
        val fixed = ThreeAssets.standalone(raw)!!
        assertFalse(fixed.contains("iridis.local"))
        assertTrue(fixed.contains("https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js"))
        assertTrue(fixed.contains("https://cdn.jsdelivr.net/npm/three@0.170.0/examples/jsm/"))
        assertNull(ThreeAssets.standalone(fixed))
    }
}
