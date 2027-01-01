package com.iris.localai.agent.tools

import com.iris.localai.agent.core.Args
import com.iris.localai.agent.core.Permission
import com.iris.localai.agent.vision.VisionBridge
import com.iris.localai.data.AttachmentKind
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 3.7.37 `read_image`：纯文本模型的内置识图工具（图片理解）。
 * 把用户本轮发来的图片（或工作区/URL 图片）交给视觉引擎转写：OCR 全文、版面、场景、图表与不确定点；
 * 未配置视觉接口时退回 full 版离线 OCR。普通对话/智能体也会自动转写用户本轮发图，工具用于按需细看。
 */
object ReadImageTool : SuspendTool {
    override val name = "read_image"
    override val label = "图片理解"
    override val description = "让纯文本模型看懂图片：识别画面、物体、图表、界面并完整提取图中文字（内置图片理解，支持 Gemini / OpenAI 兼容视觉接口，离线可 OCR）"
    override val promptLine = "read_image(index? = 1, path?/url?, prompt?): look at an image for this text-only model — returns OCR text, layout, scene, charts and visual details (index selects the user's attached image #1..#n; path/url for another image; prompt for a specific question)"
    override val risk = ToolRisk.NETWORK
    override val defaultPermission: Permission get() = Permission.ALLOW
    override val group = ToolGroup.OTHER

    override suspend fun runSuspend(args: JsonObject, env: ToolEnv, progress: (String) -> Unit): ToolResult {
        val ctx = env.context ?: return ToolResult(false, "Error: 当前环境不能使用图片理解（缺少 Android 上下文）", "不可用")
        val imgs = env.attachments.filter { it.kind == AttachmentKind.IMAGE }
        val explicit = Args.str(args, "source", "path", "url", "image", "file")?.trim()?.takeIf { it.isNotEmpty() }
        val source: String
        val label: String
        if (explicit != null) {
            source = explicit
            label = File(explicit).name.ifBlank { explicit.take(40) }
        } else {
            if (imgs.isEmpty()) return ToolResult(false, "Error: 本轮消息没有图片附件；请用户先上传图片，或用 path/url 指定图片。如果只是想看当前浏览器/本地预览画面，不要调图片理解，直接调用 browser(action=\"shot\")。", "没有图片")
            val idx = (Args.int(args, "index", "id", "n") ?: 1).coerceIn(1, imgs.size)
            source = imgs[idx - 1].path
            label = "图片 #$idx ${imgs[idx - 1].name}"
            if (imgs.size > 1) progress("正在理解 $label（共 ${imgs.size} 张）…")
        }
        val focus = Args.str(args, "prompt", "question", "focus", "q")?.trim().orEmpty()
        val forceOcr = Args.str(args, "mode", "action")?.trim()?.lowercase() == "ocr"
        progress(if (forceOcr) "正在离线 OCR 提取图中文字…" else "正在理解图片（OCR + 画面识别）…")
        val r = withContext(Dispatchers.IO) { VisionBridge.describe(ctx, source, focus, forceOcr) }
        if (!r.ok || r.text.isBlank()) {
            return ToolResult(false, "Error: ${r.error ?: "识图失败"}", "识图失败")
        }
        val out = buildString {
            append("【").append(label).append(" · ").append(r.source).append("】\n")
            if (r.ocrOnly) append("（仅文字 OCR，未理解画面；如需画面/图表识别请配置视觉接口）\n")
            append(r.text.trim())
            if (imgs.size > 1 && explicit == null && focus.isEmpty()) {
                append("\n\n提示：用户本轮还有 ").append(imgs.size).append(" 张图片，可继续用 read_image(index=N) 查看其他图片。")
            }
        }
        return ToolResult(true, capTokens(out, env.outputTokens * 4), "图片理解完成")
    }
}
