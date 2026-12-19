package com.iris.localai.agent.gui

/** 只读识屏所需的数据类型（没有执行动作的能力）。 */
data class GuiObservation(
    val screenshot: String?,
    val width: Int,
    val height: Int,
    val tree: UiNode?,
    val foregroundPkg: String? = null,
)

/** one text line found by OCR, in screen pixels (same space as [UiNode.bounds]). */
data class OcrLine(val text: String, val bounds: PxRect)

/** on-device OCR of a screenshot (full flavour: ML Kit Chinese, bundled). */
fun interface GuiOcr {
    suspend fun recognize(screenshot: String, screenW: Int, screenH: Int): List<OcrLine>
}
