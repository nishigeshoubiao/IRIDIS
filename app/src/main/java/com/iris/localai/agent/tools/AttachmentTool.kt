package com.iris.localai.agent.tools

import com.iris.localai.agent.core.Args
import com.iris.localai.data.AttachmentKind
import com.iris.localai.util.io.Attachments
import kotlinx.serialization.json.JsonObject

/**
 * 3.6.5 `user_attachments`：列出用户本轮发来的图片/文件（#1、#2…），或读取其中一个的文本内容。
 * 主要用于模型想确认附件清单，或在对话中途需要重新查看文本/信息时。
 */
object AttachmentTool : AgentTool {
    override val name = "user_attachments"
    override val label = "用户附件"
    override val description = "查看用户这轮发来的图片/文件，或读取其中文本内容"
    override val promptLine = "user_attachments(action?, id?): list the user's uploaded images/files this turn (#1, #2...); " +
        "action=read, id=N returns the text of attachment #N (binary images/files return metadata only)"
    override val risk = ToolRisk.SAFE

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        val list = env.attachments
        if (list.isEmpty()) return ToolResult(true, "用户本轮没有发送图片或文件。", "没有附件")
        val action = Args.str(args, "action")?.trim()?.lowercase() ?: "list"
        if (action == "read" || action == "get" || action == "text") {
            val id = Args.str(args, "id", "index", "ref", "name")?.trim()
                ?: return ToolResult(false, "Error: action=read 需要 id（如 1）", "缺少 id")
            val a = id.toIntOrNull()?.let { list.getOrNull(it - 1) }
                ?: list.firstOrNull { it.name.equals(id, ignoreCase = true) }
                ?: return ToolResult(false, "Error: 找不到附件 $id，可用：${list.indices.joinToString("，") { "#${it + 1} ${list[it].name}" }}", "找不到附件")
            val body = when {
                a.kind == AttachmentKind.TEXT && a.text != null -> a.text.trimEnd() + if (a.truncated) "\n…[文件较长，只附上前 ${a.text.length} 字]" else ""
                a.kind == AttachmentKind.IMAGE -> "[图片 ${a.name}（${Attachments.sizeLabel(a.sizeBytes)}）无法转成文字；可交给支持视觉的模型查看，或用 MCP 占位符 @attachment:${indexOf(list, a) + 1} 上传]"
                a.kind == AttachmentKind.AUDIO -> a.text?.takeIf { it.isNotBlank() } ?: "[音频 ${a.name}，没有转写文本]"
                a.kind == AttachmentKind.VIDEO -> a.text?.takeIf { it.isNotBlank() } ?: "[视频 ${a.name}，没有转写文本]"
                else -> "[文件 ${a.name}（${Attachments.sizeLabel(a.sizeBytes)}）是二进制格式，无法读取文本；可用 MCP 占位符 @attachment:${indexOf(list, a) + 1} 上传]"
            }
            val out = capTokens(body, env.outputTokens)
            return ToolResult(true, out, "读取附件 ${a.name}")
        }
        val out = buildString {
            append("用户本轮发了 ").append(list.size).append(" 个附件：\n")
            list.forEachIndexed { i, a ->
                append("#").append(i + 1).append(' ').append(a.name)
                append(" | ").append(a.kind.name.lowercase())
                append(" | ").append(Attachments.sizeLabel(a.sizeBytes))
                a.mime?.takeIf { it.isNotBlank() }?.let { append(" | ").append(it) }
                a.text?.let { if (a.kind == AttachmentKind.TEXT) append(" | 文本 ").append(it.length).append(" 字") }
                append('\n')
            }
            append("上传给 MCP 工具：参数写 @attachment:编号（data URI）或 @attachment_b64:编号（纯 base64）")
        }
        return ToolResult(true, out, "${list.size} 个附件")
    }

    private fun indexOf(list: List<com.iris.localai.data.Attachment>, a: com.iris.localai.data.Attachment): Int =
        list.indexOfFirst { it === a || it.path == a.path }.coerceAtLeast(0)
}