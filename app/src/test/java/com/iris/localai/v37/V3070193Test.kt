package com.iris.localai.v37

import com.iris.localai.ui.chat.WebBuild
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 3.7.193：续做绑定已有 HTML、禁止虚报浏览器验证、网页任务无进展保护提示。 */
class V3070193Test {
    private val tools = setOf("write", "edit", "browser", "read")

    @Test fun continueRequestBindsExistingIndexInsteadOfIndex2() {
        val dir = File(System.getProperty("java.io.tmpdir"), "iridis-37193-" + System.nanoTime()).also { it.mkdirs() }
        File(dir, "index.html").writeText("<!DOCTYPE html><html><body>old</body></html>")
        val history = "全新任务，不能用已有的文件，制作雨夜便利店 Three.js 场景\n工具目标：index-2.html\n工作区只有 index.html"
        val spec = WebBuild.continueSpec("在原有文件上继续做", history, dir, tools)
        assertNotNull(spec)
        assertEquals("index.html", spec!!.target)
        assertTrue(spec.continuation)
        val note = WebBuild.directNote(spec)
        assertTrue(note.contains("不要另建 index.html 的副本"))
        assertTrue(note.contains("index-2.html"))
        assertTrue(note.contains("禁止写「验证通过"))
        dir.deleteRecursively()
    }

    @Test fun freshTaskWithNegatedReuseStillCreatesUniqueTarget() {
        val dir = File(System.getProperty("java.io.tmpdir"), "iridis-37193f-" + System.nanoTime()).also { it.mkdirs() }
        File(dir, "index.html").writeText("<!DOCTYPE html><html><body>old</body></html>")
        val text = "全新任务，不能查记忆，不能用已有的文件，制作雨夜便利店 Three.js 场景"
        assertNull(WebBuild.continueSpec(text, "", dir, tools))
        val spec = WebBuild.detect(text, dir, tools)
        assertNotNull(spec)
        assertTrue(spec!!.target != "index.html")
        dir.deleteRecursively()
    }

    @Test fun normalDirectNoteWarnsAgainstFakeVerification() {
        val spec = WebBuild.Spec("scene.html", "一次成稿 · scene.html", "做一个 Three.js 场景")
        val note = WebBuild.directNote(spec)
        assertTrue(note.contains("验证结论必须来自本轮真实工具结果"))
        assertTrue(note.contains("截图全黑"))
    }
}
