package com.iris.localai.v37

import com.iris.localai.agent.tools.ToolEnv
import com.iris.localai.agent.tools.WriteTool
import com.iris.localai.agent.tools.fillSingleShotWritePath
import com.iris.localai.agent.workspace.UndoStore
import com.iris.localai.agent.workspace.WorkspaceSandbox
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 3.7.174：一次成稿 write 漏 path 时自动补目标，补不了时只回短提示。 */
class V3070174Test {
    private fun args(vararg kv: Pair<String, String>) = JsonObject(kv.associate { it.first to JsonPrimitive(it.second) })
    private fun newEnv(): Pair<ToolEnv, File> {
        val root = Files.createTempDirectory("v3174").toFile()
        val ws = File(root, "workspace").apply { mkdirs() }
        return ToolEnv(WorkspaceSandbox(ws), UndoStore(File(root, ".undo-test")), webWriteTarget = "index.html") to ws
    }

    @Test fun fillsMissingPathFromSingleShotTarget() {
        val original = args("content" to "<html></html>", "append" to "true")
        val fixed = fillSingleShotWritePath(original, "index-2.html")
        assertEquals("index-2.html", fixed["path"]?.let { (it as JsonPrimitive).content })
        assertEquals("true", fixed["append"]?.let { (it as JsonPrimitive).content })
        assertEquals("<html></html>", fixed["content"]?.let { (it as JsonPrimitive).content })
        // 有 path 或没有目标时不动
        val withPath = args("path" to "a.html", "content" to "x")
        assertSame(withPath, fillSingleShotWritePath(withPath, "index.html"))
        val noTarget = args("content" to "x")
        assertSame(noTarget, fillSingleShotWritePath(noTarget, null))
    }

    @Test fun writeToolAutoFillsAndWritesTarget() {
        val (env, ws) = newEnv()
        val r = WriteTool.run(args("content" to "<html><svg></svg></html>"), env)
        assertTrue(r.output, r.ok)
        assertEquals("<html><svg></svg></html>", File(ws, "index.html").readText())
    }

    @Test fun writeToolMissingPathWithoutTargetIsShort() {
        val root = Files.createTempDirectory("v3174b").toFile()
        val ws = File(root, "workspace").apply { mkdirs() }
        val env = ToolEnv(WorkspaceSandbox(ws), UndoStore(File(root, ".undo-test")))
        val r = WriteTool.run(args("content" to "x"), env)
        assertFalse(r.ok)
        assertTrue(r.output, r.output.length < 140)
        assertFalse(r.output.contains("Usage:"))
    }
}