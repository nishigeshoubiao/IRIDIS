package com.iris.localai.v37

import com.iris.localai.ui.markdown.HtmlBlocks
import com.iris.localai.ui.markdown.HtmlSandbox
import com.iris.localai.ui.markdown.ThreeAssets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.194：importmap 必须在任何 module 脚本之前；文件末尾/多份 importmap 要合并前置。 */
class V3070194Test {
    private val late = """
        <!DOCTYPE html>
        <html><head><title>雨夜便利店街角</title></head>
        <body>
        <script type="module">
          import * as THREE from 'three';
          import { OrbitControls } from 'three/addons/controls/OrbitControls.js';
          console.log(THREE.REVISION);
        </script>
        <script type="importmap">{"imports":{"three":"https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js","three/addons/":"https://cdn.jsdelivr.net/npm/three@0.170.0/examples/jsm/"}}</script>
        <script type="module">console.log('TEST RENDER OK')</script>
        </body></html>
    """.trimIndent()

    @Test fun lateImportMapIsRemovedAndInjectedBeforeModules() {
        assertFalse(ThreeAssets.hasImportMap(late))
        val (prepared, tag) = ThreeAssets.prepare(late)
        assertNotNull(tag)
        assertTrue(tag!!.contains("<script type=\"importmap\">"))
        assertTrue(tag.contains("\"three\":\"https://iridis.local/three/build/three.module.js\""))
        assertTrue(tag.contains("\"three/addons/\":\"https://iridis.local/three/examples/jsm/\""))
        assertFalse(prepared.contains("type=\"importmap\""))
        assertTrue(prepared.contains("from 'three'"))
        // 调用方（本地预览/RichContent）把返回的 tag 放进 <head> 后，map 在首个 module 之前
        val injected = prepared.replace("<head>", "<head>$tag", ignoreCase = true)
        assertTrue(ThreeAssets.hasImportMap(injected))
        assertTrue(injected.indexOf("type=\"importmap\"") < injected.indexOf("type=\"module\""))
        assertEquals(1, Regex("type=\"importmap\"").findAll(injected).count())
    }

    @Test fun htmlSandboxDocumentMovesLateImportMapIntoHead() {
        val doc = HtmlSandbox.document(late, HtmlBlocks.Kind.HTML, allowImages = false)
        assertEquals(1, Regex("type=\"importmap\"").findAll(doc).count())
        assertTrue(doc.indexOf("type=\"importmap\"") < doc.indexOf("type=\"module\""))
        assertTrue(doc.contains("\"three\":\"https://iridis.local/three/build/three.module.js\""))
    }

    @Test fun earlyImportMapIsKeptInPlace() {
        val early = """
            <!DOCTYPE html><html><head>
            <script type="importmap">{"imports":{"three":"https://unpkg.com/three@0.160.0/build/three.module.js"}}</script>
            </head><body><script type="module">import * as THREE from 'three';</script></body></html>
        """.trimIndent()
        assertTrue(ThreeAssets.hasImportMap(early))
        val (prepared, tag) = ThreeAssets.prepare(early)
        assertNull(tag)
        assertTrue(ThreeAssets.hasImportMap(prepared))
        assertEquals(1, Regex("type=\"importmap\"").findAll(prepared).count())
        assertTrue(prepared.indexOf("type=\"importmap\"") < prepared.indexOf("type=\"module\""))
    }

    @Test fun multipleImportMapsAreMergedAndMovedBeforeModules() {
        val multi = """
            <html><head><script type="importmap">{"imports":{"three":"https://unpkg.com/three@0.160.0/build/three.module.js"}}</script></head>
            <body><script type="module">import * as THREE from 'three';</script>
            <script type="importmap">{"imports":{"three/addons/":"https://unpkg.com/three@0.160.0/examples/jsm/"}}</script></body></html>
        """.trimIndent()
        val (prepared, tag) = ThreeAssets.prepare(multi)
        assertNotNull(tag)
        assertTrue(tag!!.contains("\"three\":\"https://iridis.local/three/build/three.module.js\""))
        assertTrue(tag.contains("\"three/addons/\":\"https://iridis.local/three/examples/jsm/\""))
        assertEquals(0, Regex("type=\"importmap\"").findAll(prepared).count())
    }
}
