package com.iris.localai.v37

import com.iris.localai.ui.chat.WebBuild
import com.iris.localai.ui.markdown.ThreeAssets
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 3.7.195：收尾硬门禁要识别原文件里的末尾 importmap 和 TEST 调试脚本。 */
class V3070195Test {
    private val broken = """
        <!DOCTYPE html><html><head><title>demo</title></head><body>
        <script type="module">import * as THREE from 'three';</script>
        <script type="importmap">{"imports":{"three":"https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js"}}</script>
        <script type="module">console.log('TEST RENDER OK');</script>
        </body></html>
    """.trimIndent()

    @Test fun detectsLateImportMapAndTestModule() {
        val issue = ThreeAssets.structureIssue(broken)
        assertTrue(issue != null && issue.contains("importmap 位于第 3 行"))
        assertTrue(issue!!.contains("TEST 调试 module 脚本"))
    }

    @Test fun cleanHtmlHasNoIssue() {
        val clean = """
            <!DOCTYPE html><html><head>
            <script type="importmap">{"imports":{"three":"https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js"}}</script>
            </head><body><script type="module">import * as THREE from 'three';</script></body></html>
        """.trimIndent()
        assertNull(ThreeAssets.structureIssue(clean))
    }

    @Test fun webBuildReadsTargetStructure() {
        val dir = java.nio.file.Files.createTempDirectory("iris-v3070195").toFile()
        try {
            File(dir, "index.html").writeText(broken)
            assertTrue(WebBuild.htmlStructureIssue(dir, "index.html")?.contains("importmap") == true)
            assertNull(WebBuild.htmlStructureIssue(dir, "notes.txt"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
