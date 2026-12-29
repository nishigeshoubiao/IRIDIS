package com.iris.localai.v37

import com.iris.localai.ui.chat.agentThinkingStreamText
import com.iris.localai.util.thinking.ThinkParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.178：智能体流式预览只显示思考块，不把思考后的过程正文当答案露出。 */
class V3070178Test {
    @Test fun openThinkKeepsAllThinking() {
        val out = agentThinkingStreamText("<think>\n次数，我直接检查关键点：黑屏最可能原因…")!!
        val parts = ThinkParser.parse(out)
        assertTrue(parts.thinkingOpen)
        assertEquals("次数，我直接检查关键点：黑屏最可能原因…", parts.thinking)
        assertEquals("", parts.answer)
    }

    @Test fun hidesProcessProseAfterClosedThink() {
        val raw = "<think>\n先分析结构，再决定是否用 edit 补全。</think>\n\n次数，我直接检查关键点：黑屏最可能原因…<tool_call>"
        val out = agentThinkingStreamText(raw)!!
        val parts = ThinkParser.parse(out)
        assertFalse(parts.thinkingOpen)
        assertEquals("先分析结构，再决定是否用 edit 补全。", parts.thinking)
        assertEquals("", parts.answer)
        assertFalse(out.contains("黑屏最可能原因"))
    }

    @Test fun wrapsLongUntaggedReasoningAsThinking() {
        // 旧路径无 <think> 开标签、超过 600 字且不以固定词开头时，ThinkParser 会误当正文；预览必须先包成思考块。
        val longReasoning = "次数，我直接检查关键点：" + "黑屏最可能原因分析。".repeat(90)
        val out = agentThinkingStreamText(longReasoning)!!
        val parts = ThinkParser.parse(out)
        assertTrue(parts.thinkingOpen)
        assertTrue(parts.thinking.startsWith("次数，我直接检查关键点"))
        assertEquals("", parts.answer)
    }

    @Test fun handlesCloseOnlyLegacyShape() {
        val out = agentThinkingStreamText("推理过程</think>这里是正文")!!
        val parts = ThinkParser.parse(out)
        assertEquals("推理过程", parts.thinking)
        assertEquals("", parts.answer)
        assertFalse(out.contains("这里是正文"))
    }

    @Test fun emptyClosedThinkReturnsNull() {
        assertNull(agentThinkingStreamText("<think>\n</think>\n\n正文已经开始"))
        assertNull(agentThinkingStreamText(""))
    }
}
