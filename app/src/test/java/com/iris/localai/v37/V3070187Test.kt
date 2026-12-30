package com.iris.localai.v37

import com.iris.localai.data.AppSettings
import com.iris.localai.data.EffectiveModelConfig
import com.iris.localai.data.ModelFormat
import com.iris.localai.data.ModelOverrides
import com.iris.localai.engine.mobi.MobiBundle
import com.iris.localai.engine.mobi.MobiKvPrecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/** 3.7.187：MobiInfer v0.5.14 草稿升级校验与 KV Cache 精度设置。 */
class V3070187Test {
    @Test fun qwen4HQuantSizesMatchOfficialV0514() {
        // 官方 v0.5.14 Qwen4 五档 installed totalBytes（草稿升级到 347,373,728 字节后）。
        assertEquals(24_277_479_397L, MobiBundle.QWEN4_HQ2.totalBytes)
        assertEquals(25_485_435_430L, MobiBundle.QWEN4_MIX23.totalBytes)
        assertEquals(28_304_010_907L, MobiBundle.QWEN4_HQ3.totalBytes)
        assertEquals(32_330_537_853L, MobiBundle.QWEN4_HQ4.totalBytes)
        assertEquals(38_917_773_246L, MobiBundle.QWEN4_HQ5.totalBytes)
    }

    @Test fun oldDraftIsRejectedAsOutdatedAndNewDraftAccepted() {
        val dir = File(System.getProperty("java.io.tmpdir"), "mobi-draft-test-" + System.nanoTime()).apply { mkdirs() }
        try {
            // 目录名直接命中 HQ4 规格，模拟已装模型目录。
            val bundle = File(dir, "Qwen4-35B-A3B-gguf-hexagon-iq4-nl").apply { mkdirs() }
            val draft = File(bundle, "models/Qwen4-35B-A3B-DFlashSpine-IQ4.gguf")
            draft.parentFile?.mkdirs()
            RandomAccessFile(draft, "rw").use { it.setLength(317_882_528L) } // v0.5.13 旧草稿
            assertNull(MobiBundle.draftFile(bundle))
            assertTrue(MobiBundle.draftNeedsUpdate(bundle))
            RandomAccessFile(draft, "rw").use { it.setLength(347_373_728L) } // v0.5.14 新草稿
            assertNotNull(MobiBundle.draftFile(bundle))
            assertFalse(MobiBundle.draftNeedsUpdate(bundle))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun kvPrecisionNormalizeAndSegments() {
        assertEquals(MobiKvPrecision.AUTO, MobiKvPrecision.normalize(null))
        assertEquals(MobiKvPrecision.AUTO, MobiKvPrecision.normalize("???nearest"))
        assertEquals(MobiKvPrecision.F16, MobiKvPrecision.normalize(" F16 "))
        assertEquals(MobiKvPrecision.Q8_0, MobiKvPrecision.normalize("q8_0"))
        assertEquals(MobiKvPrecision.TQ4_0, MobiKvPrecision.normalize("TQ4_0"))
        assertEquals(MobiKvPrecision.Q8_0, MobiKvPrecision.fromSegment(2))
        assertEquals(3, MobiKvPrecision.segmentIndex("tq4_0"))
        assertEquals(0, MobiKvPrecision.segmentIndex("auto"))
    }

    @Test fun kvPrecisionWritesOfficialPrefFileAndAutoRemovesIt() {
        val cache = File(System.getProperty("java.io.tmpdir"), "mobi-kv-test-" + System.nanoTime()).apply { mkdirs() }
        try {
            MobiKvPrecision.syncPrefFile(cache, "tq4_0")
            val pref = File(cache, MobiKvPrecision.PREF_FILE)
            assertTrue(pref.isFile)
            assertEquals("tq4_0", pref.readText(Charsets.UTF_8))
            assertFalse(File(cache, MobiKvPrecision.PREF_FILE + ".tmp").exists())

            MobiKvPrecision.syncPrefFile(cache, "f16")
            assertEquals("f16", pref.readText(Charsets.UTF_8))

            MobiKvPrecision.syncPrefFile(cache, "auto")
            assertFalse(pref.exists())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun kvPrecisionIsPerModelOverrideAndReloadSensitive() {
        val o = ModelOverrides(kvPrecision = "TQ4_0").sanitized()
        assertEquals("tq4_0", o.kvPrecision)
        assertNull(ModelOverrides(kvPrecision = "bogus").sanitized().kvPrecision)
        val eff = EffectiveModelConfig.resolve(AppSettings(), ModelFormat.MOBI, o)
        assertEquals("tq4_0", eff.mobiKvPrecision)
        assertEquals("auto", EffectiveModelConfig.resolve(AppSettings(), ModelFormat.MOBI, null).mobiKvPrecision)
        assertNotEquals(ModelOverrides().loadSignature(), ModelOverrides(kvPrecision = "q8_0").loadSignature())
    }
}
