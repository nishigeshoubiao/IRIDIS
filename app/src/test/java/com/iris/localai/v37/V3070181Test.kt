package com.iris.localai.v37

import com.iris.localai.ui.chat.WebBuild
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 3.7.181：初始化 Vite/Three.js 任务应直接进入 3 阶段，旧的 7 批网页计划「继续」时切回 3 阶段。 */
class V3070181Test {
    private val tools = setOf("write", "edit", "browser", "read")

    @Test fun initViteThreeTaskUsesThreeStages() {
        val dir = File(System.getProperty("java.io.tmpdir"), "iridis-37181-" + System.nanoTime()).also { it.mkdirs() }
        // 已有旧 index.html 也不应该退回「改已有页面」分支，而是新建干净目标。
        File(dir, "index.html").writeText("<html>old</html>")
        val spec = WebBuild.detect("初始化 Vite + Three.js 项目，搭建场景、相机和微缩街角", dir, tools)
        assertNotNull(spec)
        assertEquals(3, spec!!.stages.size)
        assertTrue(spec.target != "index.html")
        assertEquals(0, spec.startStage)
        dir.deleteRecursively()
    }

    @Test fun resumeOldWebBatchPlanReturnsThreeStages() {
        val dir = File(System.getProperty("java.io.tmpdir"), "iridis-37181r-" + System.nanoTime()).also { it.mkdirs() }
        val spec = WebBuild.resumeSpec(
            "初始化 Vite + Three.js 项目，搭建雨夜便利店微缩场景",
            dir, tools,
            "批次1：初始化Vite+Three.js项目\n批次2：构建底座地面\n批次3：建模便利店主体\n批次4：店内陈设\n批次5：街角元素\n批次6：灯光\n批次7：验证",
        )
        assertNotNull(spec)
        assertEquals(3, spec!!.stages.size)
        assertEquals("index.html", spec.target)
        assertEquals(0, spec.startStage)

        File(dir, "index.html").writeText("<!DOCTYPE html><html><body><script type=\"module\">import * as THREE from 'three'; scene.add(new THREE.Mesh(new THREE.BoxGeometry(), new THREE.MeshBasicMaterial())); function animate(){ requestAnimationFrame(animate); renderer.render(scene,camera); } animate();</script></body></html>")
        val resumed = WebBuild.resumeSpec("初始化 Vite + Three.js 项目，搭建雨夜便利店微缩场景", dir, tools, "批次1：初始化项目")
        assertNotNull(resumed)
        assertEquals("index.html", resumed!!.target)
        assertEquals(1, resumed.startStage)
        assertEquals(3, resumed.stages.size)
        dir.deleteRecursively()
    }
}
