package com.iris.localai.v37

import com.iris.localai.ui.markdown.ThreeAssets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.199：完全离线单文件把 three 与用到的 addons 内联为 data URL。 */
class V3070199Test {
    private val fake = mapOf(
        "build/three.module.js" to "export const REVISION='170';".toByteArray(),
        "examples/jsm/controls/OrbitControls.js" to "import {x} from 'three'; export class OrbitControls{}".toByteArray(),
    )
    private val raw = """
        <!DOCTYPE html><html><head><title>offline</title></head><body>
        <script type="module">import * as THREE from 'three'; import {OrbitControls} from 'three/addons/controls/OrbitControls.js';</script>
        <script type="importmap">{"imports":{"three":"https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js","three/addons/":"https://cdn.jsdelivr.net/npm/three@0.170.0/examples/jsm/"}}</script>
        </body></html>
    """.trimIndent()

    @Test fun inlinesThreeAndUsedAddonOnly() {
        val fixed = ThreeAssets.standaloneOffline(raw) { fake[it] }
        assertNotNull(fixed)
        fixed!!
        assertTrue(fixed.contains("data:text/javascript;base64,"))
        assertFalse(fixed.contains("cdn.jsdelivr.net"))
        assertTrue(fixed.contains("OrbitControls"))
        // 没用到 GLTFLoader 不应内联。
        assertFalse(Regex("\"three/addons/loaders/GLTFLoader.js\"").containsMatchIn(fixed))
        assertTrue(fixed.indexOf("type=\"importmap\"") < fixed.indexOf("type=\"module\""))
        // 幂等。
        val again = ThreeAssets.standaloneOffline(fixed) { fake[it] }
        assertNull(again)
    }
}
