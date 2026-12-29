package com.iris.localai.v37

import com.iris.localai.ui.chat.WebBuild
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 3.7.180：3 阶段网页制作，第 1 阶段必须含渲染循环和可见对象，避免早期批次黑屏。 */
class V3070180Test {
    @Test fun stagesAreThreeAndFirstIsRunnable() {
        assertEquals(3, WebBuild.STAGES.size)
        val first = WebBuild.STAGES[0]
        assertTrue(first.title.contains("可运行"))
        assertTrue(first.focus.contains("requestAnimationFrame"))
        assertTrue(first.focus.contains("renderer.render"))
        assertTrue(first.focus.contains("Mesh"))
        assertTrue(first.focus.contains("updaters"))
    }

    @Test fun runnableSkeletonRejectsOldEmptyScene() {
        val dir = File(System.getProperty("java.io.tmpdir"), "iridis-37180-" + System.nanoTime()).also { it.mkdirs() }
        val target = "scene.html"
        val file = File(dir, target)
        file.writeText("<!DOCTYPE html><html><body><script type=\"module\">import * as THREE from 'three'; const scene = new THREE.Scene(); const camera = new THREE.PerspectiveCamera(); const renderer = new THREE.WebGLRenderer();// " + WebBuild.MARKER + "</script></body></html>")
        assertFalse(WebBuild.hasRunnableSkeleton(dir, target, "做一个 Three.js 3D 微缩场景"))

        file.writeText("<!DOCTYPE html><html><body><script type=\"module\">import * as THREE from 'three'; const scene = new THREE.Scene(); const camera = new THREE.PerspectiveCamera(); const renderer = new THREE.WebGLRenderer(); scene.add(new THREE.Mesh(new THREE.BoxGeometry(), new THREE.MeshBasicMaterial())); const updaters = []; // " + WebBuild.MARKER + "\nfunction animate(t){ requestAnimationFrame(animate); updaters.forEach(f=>f(t)); renderer.render(scene, camera); } animate();</script></body></html>")
        assertTrue(WebBuild.hasRunnableSkeleton(dir, target, "做一个 Three.js 3D 微缩场景"))
        dir.deleteRecursively()
    }
}
