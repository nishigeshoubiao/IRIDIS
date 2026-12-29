package com.iris.localai.v37

import com.iris.localai.ui.chat.WebBuild
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.184：默认网页/修复任务不再自动分批或显示阶段计划；只有分批技能才走 BatchPlanner。 */
class V3070184Test {
    @Test fun defaultWebNoteIsDirectNotStaged() {
        val spec = WebBuild.Spec("scene.html", "3 阶段制作 · scene.html", "做一个 Three.js 雨夜便利店微缩场景", WebBuild.STAGES, singleShot = false)
        val note = WebBuild.directNote(spec)
        assertTrue(note.contains("不要自动拆批"))
        assertTrue(note.contains("不要调用 plan 工具创建阶段计划"))
        assertTrue(note.contains("scene.html"))
        assertTrue(note.contains("requestAnimationFrame"))
        assertFalse(note.contains("App 已把任务拆成"))
    }

    @Test fun fixNoteNoLongerClaimsFourStageProgress() {
        val spec = WebBuild.Spec("index.html", "修复网页 · index.html", "修复 index.html 黑屏", WebBuild.FIX_STAGES)
        val note = WebBuild.fixNote(spec)
        assertFalse(note.contains("App 正在按 4 个阶段显示进度"))
        assertTrue(note.contains("不要自动拆批"))
    }
}
