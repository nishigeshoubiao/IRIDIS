package com.iris.localai.v37

import com.iris.localai.engine.mobi.effectiveDecodeMs
import org.junit.Assert.assertEquals
import org.junit.Test

/** 3.7.177：tok/s 分母不能再被温控暂停扣成 1ms 而虚高。 */
class V3070177Test {
    @Test fun usesLocalActiveDecodeWindowInsteadOfTinyServerTiming() {
        // 服务端 timings 只有 500ms、温控暂停 9.5 秒：旧逻辑 5000-9500 → 1ms。
        // 主进程：首字 1000 → 结束 11000，暂停 0，真实活跃窗 10 秒。
        assertEquals(10_000L, effectiveDecodeMs(1000, 11_000, 0, 500))
    }

    @Test fun subtractsThermalPauseFromLocalWindow() {
        // 首字 1000 → 结束 161000，其中温控暂停 150 秒，有效解码 10 秒。
        assertEquals(10_000L, effectiveDecodeMs(1000, 161_000, 150_000, 5_000))
    }

    @Test fun fallbackDoesNotCollapseDenominatorTo1ms() {
        // 没有首字时间时，若暂停比服务端 decodeMs 还长，说明 timings 本身已扣过暂停，保留 raw。
        assertEquals(5_000L, effectiveDecodeMs(0, 0, 150_000, 5_000))
        assertEquals(0L, effectiveDecodeMs(0, 0, 0, 0))
        assertEquals(8_000L, effectiveDecodeMs(0, 0, 2_000, 10_000))
    }
}
