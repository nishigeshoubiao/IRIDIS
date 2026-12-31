package com.iris.localai.v37

import com.iris.localai.agent.core.AgentOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.202：长任务结束后按「下一轮真正会发送的上下文」投影用量，不沿用将被丢弃的大 transcript。 */
class V3070202Test {
    @Test fun discardsNearFullTranscriptAndFallsBackToFreshPrompt() {
        // 32K 窗口里上一轮 transcript 已到 30K：即使下一轮勉强塞进 budget，也只剩不到 1/4 余量。
        val next = AgentOutput.nextContext(
            transcriptTokens = 30_000,
            freshPromptTokens = 10_000,
            contextTokens = 32_768,
            userMax = AgentOutput.DEFAULT_USER_MAX,
        )
        assertFalse(next.continuesTranscript)
        assertEquals(10_000, next.tokens)
    }

    @Test fun keepsSmallTranscriptThatLeavesRoomForNextReply() {
        val next = AgentOutput.nextContext(
            transcriptTokens = 20_000,
            freshPromptTokens = 10_000,
            contextTokens = 32_768,
            userMax = AgentOutput.DEFAULT_USER_MAX,
        )
        assertTrue(next.continuesTranscript)
        assertEquals(20_000, next.tokens)
    }

    @Test fun noTranscriptUsesFreshPrompt() {
        val next = AgentOutput.nextContext(
            transcriptTokens = 0,
            freshPromptTokens = 12_000,
            contextTokens = 32_768,
        )
        assertFalse(next.continuesTranscript)
        assertEquals(12_000, next.tokens)
    }

    @Test fun zeroContextUsesFreshPrompt() {
        val next = AgentOutput.nextContext(
            transcriptTokens = 20_000,
            freshPromptTokens = 8_000,
            contextTokens = 0,
        )
        assertFalse(next.continuesTranscript)
        assertEquals(8_000, next.tokens)
    }
}
