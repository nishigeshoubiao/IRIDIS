package com.iris.localai.v37

import com.iris.localai.engine.mobi.MobiVisionRecovery
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.186：识图 500 failed to process image 的恢复判定与降级提示。 */
class V3070186Test {
    @Test fun detectsImageProcessFailure() {
        assertTrue(MobiVisionRecovery.isImageProcessFailure(
            "server error: {\"error\":{\"code\":500,\"message\":\"failed to process image\",\"type\":\"server_error\"}}"))
        assertTrue(MobiVisionRecovery.isImageProcessFailure("HTTP 500: failed to process image"))
        assertTrue(MobiVisionRecovery.isImageProcessFailure("multimodal context is not loaded"))
    }

    @Test fun leavesUnrelatedErrorsAlone() {
        assertFalse(MobiVisionRecovery.isImageProcessFailure("HTTP 503: moe_prefill_allocation_error"))
        assertFalse(MobiVisionRecovery.isImageProcessFailure("HTTP 400: bad request"))
        assertFalse(MobiVisionRecovery.isImageProcessFailure("cancelled"))
        assertFalse(MobiVisionRecovery.isImageProcessFailure(null))
    }

    @Test fun fallbackTextTellsModelNotToPretendSeeingImage() {
        assertTrue(MobiVisionRecovery.textOnlyNote.contains("不要假设看到了图片内容"))
        assertTrue(MobiVisionRecovery.textOnlyNote.contains("读取 HTML 源码"))
        assertTrue(MobiVisionRecovery.visibleNotice.contains("已自动跳过截图"))
    }
}
