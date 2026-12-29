package com.iris.localai.v37

import com.iris.localai.engine.mobi.MobiServerFirst
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.176：SSE error 保留完整 JSON 后，内存保护判定字段不能再被丢掉。 */
class V3070176Test {
    private val payload = """{"code":503,"message":"Shared MoE prefill pool could not allocate or map the buffer for layer 0, group 0 (requested 196 expert slots). Memory safety limit reached: 928 MiB available, 944 MiB reserved, 34 MiB per chunk (rounded up). Free memory or shorten the prompt, then retry.","type":"moe_prefill_allocation_error","layer":0,"group":0,"required_slots":196,"available_mib":928,"reserve_mib":944,"chunk_mib":34}"""

    @Test fun parsesSseErrorPayloadKeptByStream() {
        val e = MobiServerFirst.parsePrefillMemoryError("server error: $payload")
        assertNotNull(e)
        assertEquals(928, e!!.availableMiB)
        assertEquals(944, e.reserveMiB)
        assertEquals(34, e.chunkMiB)
        assertEquals(196, e.requiredSlots)
        assertEquals(978, e.neededMiB)
        assertTrue(e.recoverable)
        assertFalse(e.userMessage(), e.userMessage().contains("\"code\""))
    }

    @Test fun parsesLegacyErrorWithDecodeDiagnostics() {
        val e = MobiServerFirst.parsePrefillMemoryError("$payload ([soc=SM8850, arch=v81, htp=1] llama_decode: failed to decode, ret = -3)")
        assertNotNull(e)
        assertTrue(e!!.recoverable)
    }

    @Test fun parsesLegacyWrappedErrorWithChineseParentheses() {
        val text = "提交用户消息失败（-3）：$payload（([soc=SM8850, arch=v81, htp=1] llama_decode: failed to decode, ret = -3)）"
        val e = MobiServerFirst.parsePrefillMemoryError(text)
        assertNotNull(e)
        assertEquals(928, e!!.availableMiB)
    }

    @Test fun parsesNestedErrorObject() {
        val text = """server error: {"error":{"code":503,"type":"moe_prefill_allocation_error","available_mib":900,"reserve_mib":944,"chunk_mib":34}}"""
        val e = MobiServerFirst.parsePrefillMemoryError(text)
        assertNotNull(e)
        assertEquals(900, e!!.availableMiB)
        assertTrue(e.recoverable)
    }

    @Test fun ignoresMessageOnlyAndUnrelatedErrors() {
        assertNull(MobiServerFirst.parsePrefillMemoryError("server error: Shared MoE prefill pool could not allocate"))
        assertNull(MobiServerFirst.parsePrefillMemoryError("""server error: {"type":"unavailable_error","message":"x"}"""))
        assertNull(MobiServerFirst.parsePrefillMemoryError(null))
    }
}
