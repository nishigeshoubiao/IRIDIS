package com.iris.localai.v37

import com.iris.localai.engine.mobi.MobiServerFirst
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.175：Shared MoE prefill 内存保护错误的解析、可恢复判定与中文短提示。 */
class V3070175Test {
    private val body = """HTTP 503: {"code":503,"message":"Shared MoE prefill pool could not allocate","type":"moe_prefill_allocation_error","layer":0,"group":0,"required_slots":196,"available_mib":969,"reserve_mib":944,"chunk_mib":34}"""

    @Test fun parsesRecoverablePrefillMemoryGuard() {
        val e = MobiServerFirst.parsePrefillMemoryError(body)
        assertNotNull(e)
        assertEquals(969, e!!.availableMiB)
        assertEquals(944, e.reserveMiB)
        assertEquals(34, e.chunkMiB)
        assertEquals(978, e.neededMiB)
        assertTrue(e.recoverable)
        val msg = e.userMessage()
        assertTrue(msg, msg.contains("可用内存不足"))
        assertTrue(msg, msg.contains("969"))
        assertFalse(msg, msg.contains("\"code\""))
    }

    @Test fun ignoresOtherOrNonRecoverableErrors() {
        assertNull(MobiServerFirst.parsePrefillMemoryError("HTTP 500: {\"type\":\"unavailable_error\"}"))
        val ok = """HTTP 503: {"type":"moe_prefill_allocation_error","available_mib":1200,"reserve_mib":944,"chunk_mib":34}"""
        val e = MobiServerFirst.parsePrefillMemoryError(ok)
        assertNotNull(e)
        assertFalse(e!!.recoverable)
    }
}