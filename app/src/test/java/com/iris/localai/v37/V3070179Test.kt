package com.iris.localai.v37

import com.iris.localai.engine.mobi.MOBI_PREFILL_SHRINK_LOW_MB
import com.iris.localai.engine.mobi.MobiServerFirst
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.179：16GB 机型后台全关时可用内存 ~824 MiB，预填充保护不应再拒绝。 */
class V3070179Test {
    private fun hardFloorMb(shrinkLowMb: Int): Int {
        val soft = maxOf(shrinkLowMb, 512)
        return minOf(1024, maxOf(minOf(512, soft), soft - 256))
    }

    @Test fun loweredFloorFitsObservedAvailableMemory() {
        assertEquals(768, MOBI_PREFILL_SHRINK_LOW_MB)
        val hard = hardFloorMb(MOBI_PREFILL_SHRINK_LOW_MB)
        assertEquals(512, hard)
        // 本轮 34 MiB 分块 + 硬下限必须 <= 截图中的 824 MiB 可用内存
        assertTrue(hard + 34 <= 824)
        // 旧默认 1200 时确实会失败
        assertTrue(hardFloorMb(1200) + 34 > 824)
    }

    @Test fun messageNoLongerClaimsSharedMemory() {
        val msg = MobiServerFirst.PrefillMemory(824, 512, 34).userMessage()
        assertTrue(msg, msg.contains("可用内存不足"))
        assertFalse(msg, msg.contains("共享内存"))
    }
}
