package com.iris.localai.v37

import com.iris.localai.agent.core.AgentStep
import com.iris.localai.agent.core.StepStatus
import com.iris.localai.agent.web.BrowserTool
import com.iris.localai.ui.chat.WebBuild
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.7.242：本地预览空白快照不再被误判为黑屏/验证失败；提示明确加载快照与内置 addon 范围。 */
class V3070242Test {
    private fun steps(detail: String) = listOf(
        AgentStep(tool = "edit", args = "path=index.html", status = StepStatus.OK),
        AgentStep(tool = "browser", args = "action=open, url=index.html", status = StepStatus.OK, detail = detail),
    )

    @Test fun emptyTextSnapshotWithRenderedFramesCountsAsVerified() {
        val body = "[(no title) — http://127.0.0.1:42349/index.html]\n(empty page)\n" +
            "【画面信息】截图 735x987 像素；视口 210x282，真实画布显示 210x282（画布铺满视口 100%，整张截图都是渲染区），已渲染 5 帧。"
        assertTrue(WebBuild.isBrowserVerified(steps(body), "index.html"))
    }

    @Test fun emptyTextSnapshotWithoutCanvasProofStillFails() {
        val body = "[(no title) — http://127.0.0.1:42349/index.html]\n(empty page)"
        assertFalse(WebBuild.isBrowserVerified(steps(body), "index.html"))
    }

    @Test fun promptTreatsEmptyPageWithoutErrorAsLoadingSnapshot() {
        assertTrue(BrowserTool.promptLine.contains("(empty page) WITHOUT any script error"))
        assertTrue(BrowserTool.promptLine.contains("OutlineEffect"))
        assertTrue(BrowserTool.promptLine.contains("ONLY those three addons are bundled"))
    }
}
