package com.iris.localai.v37

import com.iris.localai.ui.markdown.ThreeAssets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.196：本地预览剔除末尾 TEST 调试 module，但结构检查仍能识别原文件的问题。 */
class V3070196Test {
    private val broken = """
        <!DOCTYPE html><html><head><title>demo</title></head><body>
        <script type="module">import * as THREE from 'three'; console.log(THREE.REVISION);</script>
        <script type="importmap">{"imports":{"three":"https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js"}}</script>
        <script type="module">console.log('TEST RENDER OK');</script>
        </body></html>
    """.trimIndent()

    @Test fun previewRemovesTrailingTestModuleButKeepsMain() {
        val (prepared, tag) = ThreeAssets.prepare(broken)
        assertTrue(tag != null && tag.contains("<script type=\"importmap\">"))
        assertFalse(prepared.contains("TEST RENDER OK"))
        assertTrue(prepared.contains("console.log(THREE.REVISION)"))
        assertTrue(prepared.indexOf("type=\"importmap\"") < prepared.indexOf("type=\"module\""))
    }

    @Test fun structureIssueStillFlagsOriginalHtml() {
        val issue = ThreeAssets.structureIssue(broken)
        assertTrue(issue != null && issue.contains("importmap") && issue.contains("TEST 调试 module 脚本"))
    }
}
