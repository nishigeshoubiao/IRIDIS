package com.iris.localai.v37

import com.iris.localai.data.ChatExport
import com.iris.localai.data.ChatMessage
import com.iris.localai.data.Conversation
import com.iris.localai.data.Role
import com.iris.localai.ui.chat.normalizeAgentThinkingPrefix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class V3070191Test {
    private fun msg(content: String) = ChatMessage(
        id = "a", role = Role.ASSISTANT, content = content, createdAt = 120_000, modelName = "Qwen"
    )

    @Test fun thinkingSupportsPrefilledCloseOnlyFormat() {
        val m = msg("我先分析需求。</think>\n\n完成。")
        assertEquals("我先分析需求。", ChatExport.thinking(m))
        assertEquals("完成。", ChatExport.text(m))
    }

    @Test fun thinkingSupportsOpenTagAndUnclosedFormat() {
        assertEquals("想", ChatExport.thinking(msg("<think>想</think>你好！")))
        assertEquals("你好！", ChatExport.text(msg("<think>想</think>你好！")))
        assertEquals("还没想完", ChatExport.thinking(msg("<think>还没想完")))
    }

    @Test fun fullMarkdownAndJsonContainThinking() {
        val conv = Conversation(
            id = "c1", title = "思考导出", createdAt = 0, updatedAt = 0,
            messages = listOf(msg("先检查文件。</think>已经完成。")),
        )
        val md = ChatExport.fullMarkdown(listOf(conv), "我", "助手", "新对话", TimeZone.getTimeZone("UTC"))
        assertTrue(md.contains("思考过程"))
        assertTrue(md.contains("先检查文件。"))
        assertFalse(md.contains("</think>"))
        val json = ChatExport.json(listOf(conv), "3.7.191", 1)
        assertTrue(json.contains("\"thinking\": \"先检查文件。\""))
        assertTrue(json.contains("\"content\": \"已经完成。\""))
    }

    @Test fun normalizeAgentPrefixedThinkingOnlyWhenCloseExists() {
        assertEquals("<think>\n推理</think>正文", normalizeAgentThinkingPrefix("推理</think>正文", thinkingPrefilled = true))
        assertEquals("推理</think>正文", normalizeAgentThinkingPrefix("推理</think>正文", thinkingPrefilled = false))
        assertEquals("<think>已有</think>正文", normalizeAgentThinkingPrefix("<think>已有</think>正文", thinkingPrefilled = true))
        assertEquals("普通回答", normalizeAgentThinkingPrefix("普通回答", thinkingPrefilled = true))
    }
}
