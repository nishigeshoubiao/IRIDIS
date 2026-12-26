package com.iris.localai.agent

import com.iris.localai.agent.core.AgentCallbacks
import com.iris.localai.agent.core.AgentLoop
import com.iris.localai.agent.core.AgentModel
import com.iris.localai.agent.core.AgentOutput
import com.iris.localai.agent.core.AgentStep
import com.iris.localai.agent.core.ModelTurn
import com.iris.localai.agent.core.Permission
import com.iris.localai.agent.core.StepStatus
import com.iris.localai.agent.core.ToolCall
import com.iris.localai.agent.core.ToolCallParser
import com.iris.localai.agent.core.UserDecision
import com.iris.localai.agent.tools.AgentTool
import com.iris.localai.agent.tools.ToolEnv
import com.iris.localai.agent.tools.WriteFileTool
import com.iris.localai.agent.workspace.UndoStore
import com.iris.localai.agent.workspace.WorkspaceSandbox
import com.iris.localai.engine.PromptMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 3.7.123: 裸 Python write(...) 流式隐藏 / 截断续写 / 字面 \n 修复 / 中途问“要继续吗”自动续轮。 */
class V37123Test {
    private lateinit var tmp: File

    @Before fun setUp() {
        tmp = Files.createTempDirectory("iris37123").toFile()
        ToolCallParser.knownTools = setOf("write", "write_file", "edit", "read", "list")
    }

    @After fun tearDown() {
        ToolCallParser.knownTools = emptySet()
        tmp.deleteRecursively()
    }

    @Test fun streamingBarePythonWriteIsHiddenAndParsedPartially() {
        val raw = "好的，开始写。\nwrite(path=\"rainy/index.html\", content=\"<!DOCTYPE html>\\n<html>\\n<body>const a = 1;"
        val pc = ToolCallParser.partialCall(raw)
        assertNotNull(pc)
        assertEquals("write", pc!!.call.name)
        assertEquals("rainy/index.html", pc.call.args["path"]!!.jsonPrimitive.content)
        assertEquals("<!DOCTYPE html>\n<html>\n<body>const a = 1;", pc.call.args["content"]!!.jsonPrimitive.content)
        assertFalse(pc.closed)
        assertEquals("好的，开始写。", ToolCallParser.visibleText(raw))
    }

    @Test fun completeBarePythonWriteStopsStreamAndIsHidden() {
        val call = "write(path=\"a.html\", content=\"<html>ok</html>\")"
        val raw = "写文件。\n$call\n后面的废话"
        val end = ToolCallParser.callEnd(raw)
        assertNotNull(end)
        assertEquals(raw.indexOf("\n后面的废话"), end)
        assertEquals("写文件。", ToolCallParser.visibleText(raw.substring(0, end!!)))
        val r = ToolCallParser.parse(call)
        assertTrue(r is com.iris.localai.agent.core.ParsedReply.Call)
        assertEquals("a.html", (r as com.iris.localai.agent.core.ParsedReply.Call).call.args["path"]!!.jsonPrimitive.content)
    }

    @Test fun repairEscapedTextFixesDoubleEscapedWholeFileOnly() {
        val bad = "const a = 1;\\nconst b = 2;\\nconst c = 3;\\nconsole.log(a + b);"
        val fixed = AgentOutput.repairEscapedText(bad)
        assertEquals("const a = 1;\nconst b = 2;\nconst c = 3;\nconsole.log(a + b);", fixed)
        val normal = "const s = \"line1\\nline2\";\nfunction f() {\n  return 1;\n}\n"
        assertEquals(normal, AgentOutput.repairEscapedText(normal))
    }

    @Test fun writeFileRepairsLiteralNewlines() {
        val env = env()
        val res = WriteFileTool.run(buildJsonObject {
            put("path", "page.html")
            put("content", "<!DOCTYPE html>\\n<html>\\n<body>\\n<script>const x = 1;\\nconst y = 2;</script>\\n</body>\\n</html>")
        }, env)
        assertTrue(res.output, res.ok)
        val text = File(tmp, "ws/page.html").readText()
        assertTrue(text.startsWith("<!DOCTYPE html>\n<html>\n<body>"))
        assertFalse(text.contains("\\n"))
    }

    private class Model(private val turns: List<ModelTurn>) : AgentModel {
        private var i = 0
        val seen = ArrayList<List<PromptMessage>>()
        override suspend fun complete(messages: List<PromptMessage>, onText: (String) -> Unit): ModelTurn {
            seen += messages
            return turns.getOrElse(i++) { ModelTurn("完成。") }
        }
    }

    private class Cb : AgentCallbacks {
        var steps: List<AgentStep> = emptyList()
        override suspend fun confirm(tool: AgentTool, call: ToolCall): UserDecision = UserDecision.ALLOW_ONCE
        override fun onSteps(steps: List<AgentStep>) { this.steps = steps }
    }

    private fun env() = ToolEnv(WorkspaceSandbox(File(tmp, "ws")), UndoStore(File(tmp, "undo")))

    @Test fun truncatedBarePythonWriteSavesCompleteLinesAndContinues() = runBlocking {
        val cut = "write(path=\"page.html\", content=\"<html>\\n<body>\\n<p>hel"
        val more = "write(path=\"page.html\", content=\"<p>hello</p>\\n</body>\\n</html>\\n\", append=true)"
        val m = Model(listOf(ModelTurn(cut, truncated = true), ModelTurn(more), ModelTurn("写好了。")))
        val cb = Cb()
        AgentLoop(m, listOf(WriteFileTool), { Permission.ALLOW }, env(), cb, userTask = "做一个网页")
            .run(listOf(PromptMessage(PromptMessage.USER, "做一个网页")))
        val f = File(tmp, "ws/page.html")
        assertEquals("<html>\n<body>\n<p>hello</p>\n</body>\n</html>\n", f.readText())
        assertEquals(StepStatus.OK, cb.steps.first().status)
        assertTrue(cb.steps.first().result, "2" in cb.steps.first().result)
        assertTrue(m.seen[1].last().content.contains("append=true"))
    }

    @Test fun unfinishedPlanAutoContinuesToWriteHtml() = runBlocking {
        val plan = "已完成主体代码，下一步计划：还需要继续补充剩余代码，最终整合为独立 HTML 文件。要继续推进吗？我可以一次性补齐剩余部分。"
        val write = "write(path=\"rainy.html\", content=\"<!DOCTYPE html><html><body>ok</body></html>\")"
        val m = Model(listOf(ModelTurn(plan), ModelTurn(write), ModelTurn("完成，已生成 rainy.html。")))
        val cb = Cb()
        val out = AgentLoop(m, listOf(WriteFileTool), { Permission.ALLOW }, env(), cb, userTask = "做一个便利店网页")
            .run(listOf(PromptMessage(PromptMessage.USER, "做一个便利店网页")))
        assertTrue(File(tmp, "ws/rainy.html").isFile)
        assertTrue(out.finalText.contains("完成"))
        assertEquals(3, m.seen.size)
        assertTrue(m.seen[1].last().content.contains("继续，不要停下来"))
    }
}