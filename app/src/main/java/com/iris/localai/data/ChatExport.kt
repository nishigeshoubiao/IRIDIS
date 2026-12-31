package com.iris.localai.data

import com.iris.localai.agent.core.AgentStep
import com.iris.localai.util.thinking.ThinkParser
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 多选会话导出 — Markdown / TXT / JSON. Pure (time zone passed in), unit-tested. */
object ChatExport {
    enum class Format(val ext: String, val mime: String) {
        MARKDOWN("md", "text/markdown"), TXT("txt", "text/plain"), JSON("json", "application/json"),
        /** 3.7.152：完整导出（含思考过程、工具调用、调用过的文件、文件修改记录）。 */
        FULL_MD("md", "text/markdown"), FULL_JSON("json", "application/json")
    }

    /** 3.7.152：完整导出字段（工具调用 / 文件修改记录 / 思考过程）。 */
    @Serializable data class ExportStep(
        val tool: String,
        val title: String = "",
        val status: String = "",
        val args: String = "",
        val result: String = "",
        val lead: String = "",
        val detail: String = "",
    )
    @Serializable data class ExportEdit(
        val file: String,
        val tool: String,
        val title: String = "",
        val status: String = "",
        val result: String = "",
        val args: String = "",
        val preview: String = "",
    )
    /** 3.7.203：未激活的历史消息版本也一并导出，避免重新生成/继续后的旧步骤丢失。 */
    @Serializable data class ExportVersion(
        val index: Int,
        val active: Boolean = false,
        val content: String = "",
        val time: Long = 0,
        val model: String? = null,
        val thinking: String? = null,
        val steps: List<ExportStep> = emptyList(),
        val filesTouched: List<String> = emptyList(),
        val edits: List<ExportEdit> = emptyList(),
        val interrupted: Boolean = false,
        val error: String? = null,
        val stop: String? = null,
        val outputChars: Int = 0,
        val outputMs: Long = 0,
        val totalMs: Long = 0,
        val finishedAt: Long = 0,
    )
    @Serializable data class ExportMessage(
        val role: String,
        val content: String,
        val time: Long,
        val model: String? = null,
        val thinking: String? = null,
        val steps: List<ExportStep> = emptyList(),
        val filesTouched: List<String> = emptyList(),
        val edits: List<ExportEdit> = emptyList(),
        /** 3.7.203：结束原因 / 中断 / 错误 / 耗时，便于排查任务为何停下。 */
        val interrupted: Boolean = false,
        val error: String? = null,
        val stop: String? = null,
        val outputChars: Int = 0,
        val outputMs: Long = 0,
        val totalMs: Long = 0,
        val finishedAt: Long = 0,
        val versions: List<ExportVersion> = emptyList(),
    )
    @Serializable data class ExportConversation(val id: String, val title: String, val createdAt: Long, val updatedAt: Long, val messages: List<ExportMessage>)
    @Serializable data class ExportFile(val app: String = "IRIDIS", val version: String, val exportedAt: Long, val conversations: List<ExportConversation>)

    /**
     * What the message shows: the reasoning is left out.
     * 3.7.191：统一用 ThinkParser，兼容只有 </think> 的预填思考格式（推理…</think>正文）。
     */
    fun text(m: ChatMessage): String = ThinkParser.parse(m.content).answer

    /**
     * 3.7.152：从正文中提取模型输出的思考过程。
     * 3.7.191：以前只匹配 <think>…</think>，Qwen/MobiInfer 预填思考保存成「推理…</think>正文」时
     * thinking 为空，完整导出看不到思考过程；现在复用 ThinkParser，同时兼容 <think>…、无开头标签和未闭合格式。
     */
    fun thinking(m: ChatMessage): String = ThinkParser.parse(m.content).thinking

    private val EDIT_TOOLS = setOf("edit", "edit_file", "write", "write_file", "tidy", "delete_file")
    private val DETAIL_PATH = Regex("^文件：(.+?)（")
    private val ARG_PATH = Regex("(?:^|, )(?:path|file|file_path|filename|name|target)=([^,]+)")

    private fun pathOf(s: AgentStep): String {
        DETAIL_PATH.find(s.detail)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return ARG_PATH.find(s.args)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun stepsOfList(agentSteps: List<AgentStep>): List<ExportStep> = agentSteps.map {
        ExportStep(tool = it.tool, title = it.title, status = it.status.name, args = it.args,
            result = it.result, lead = it.lead, detail = it.detail)
    }

    fun stepsOf(m: ChatMessage): List<ExportStep> = stepsOfList(m.agentSteps)

    private fun editsOfList(agentSteps: List<AgentStep>): List<ExportEdit> = agentSteps.filter { it.tool in EDIT_TOOLS }.map {
        ExportEdit(file = pathOf(it).ifBlank { "（未知文件）" }, tool = it.tool, title = it.title,
            status = it.status.name, result = it.result, args = it.args, preview = it.detail)
    }

    fun editsOf(m: ChatMessage): List<ExportEdit> = editsOfList(m.agentSteps)

    private fun finishedAt(createdAt: Long, totalMs: Long): Long = if (totalMs > 0) createdAt + totalMs else 0

    /** 3.7.203：把消息的历史版本（含当前激活版本）整理成可导出的记录；没有版本历史时返回空。 */
    private fun versionsOf(m: ChatMessage): List<ExportVersion> {
        if (m.versions.isEmpty()) return emptyList()
        val activeIndex = MessageVersions.active(m)
        return m.versions.mapIndexed { i, v ->
            val live = i == activeIndex
            val content = if (live) m.content else v.content
            val steps = stepsOfList(if (live) m.agentSteps else v.agentSteps)
            val edits = editsOfList(if (live) m.agentSteps else v.agentSteps)
            val created = if (live) m.createdAt else v.createdAt
            val totalMs = if (live) m.totalMs else v.totalMs
            val outputMs = if (live) m.outputMs else v.outputMs
            ExportVersion(
                index = i,
                active = live,
                content = ThinkParser.parse(content).answer,
                time = created,
                model = if (live) m.modelName else v.modelName,
                thinking = ThinkParser.parse(content).thinking.takeIf { it.isNotBlank() },
                steps = steps,
                filesTouched = filesTouched(edits),
                edits = edits,
                interrupted = if (live) m.interrupted else v.interrupted,
                error = if (live) m.error else v.error,
                stop = if (live) m.agentStop else v.agentStop,
                outputChars = if (live) m.outputChars else v.outputChars,
                outputMs = outputMs,
                totalMs = totalMs,
                finishedAt = finishedAt(created, totalMs),
            )
        }
    }

    private fun filesTouched(edits: List<ExportEdit>): List<String> =
        edits.filter { it.status == "OK" && it.file != "（未知文件）" }.map { it.file }.distinct()

    private fun statusLabel(s: String): String = when (s) {
        "OK" -> "成功"; "ERROR" -> "失败"; "DENIED" -> "已拒绝"; "ASKING" -> "等待确认"; else -> "进行中"
    }

    private fun time(ms: Long, tz: TimeZone): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply { timeZone = tz }.format(Date(ms))

    fun title(c: Conversation, untitled: String): String = c.title.trim().ifEmpty { untitled }

    /** [user] / [assistant] are the role labels (localized by the caller). [full] adds thinking, tool steps and file edits. */
    fun markdown(list: List<Conversation>, user: String, assistant: String, untitled: String,
                 tz: TimeZone = TimeZone.getDefault(), full: Boolean = false): String =
        list.joinToString("\n\n---\n\n") { c ->
            buildString {
                append("# ").append(title(c, untitled)).append("\n\n")
                append("_").append(time(c.createdAt, tz)).append("_\n")
                c.messages.forEach { m ->
                    val who = if (m.role == Role.USER) user else (m.modelName?.let { "$assistant · $it" } ?: assistant)
                    append("\n**").append(who).append("** · ").append(time(m.createdAt, tz)).append("\n\n")
                    append(text(m)).append("\n")
                    if (full) {
                        val th = thinking(m)
                        if (th.isNotBlank()) append("\n**思考过程：**\n\n> ").append(th.replace("\n", "\n> ")).append("\n")
                        val steps = stepsOf(m)
                        if (steps.isNotEmpty()) {
                            append("\n**工具调用（").append(steps.size).append(" 步）：**\n\n")
                            steps.forEachIndexed { i, s ->
                                append(i + 1).append(". [").append(statusLabel(s.status)).append("] ")
                                    .append(s.title.ifBlank { s.tool })
                                if (s.result.isNotBlank()) append(" — ").append(s.result)
                                append("\n")
                                if (s.lead.isNotBlank()) append("   - 调用前思考：").append(s.lead.replace("\n", " ").take(500)).append("\n")
                                if (s.args.isNotBlank()) append("   - 参数：`").append(s.args.replace("`", "'").replace("\n", " ")).append("`\n")
                                if (s.detail.isNotBlank() && s.tool !in EDIT_TOOLS)
                                    append("   - 详情：\n\n```\n").append(s.detail).append("\n```\n")
                            }
                        }
                        val edits = editsOf(m)
                        if (edits.isNotEmpty()) {
                            append("\n**文件修改记录（").append(edits.size).append(" 条）：**\n\n")
                            edits.forEach { e ->
                                append("- [").append(statusLabel(e.status)).append("] `").append(e.file).append("` · ").append(e.result.ifBlank { e.title }).append("\n")
                                if (e.args.isNotBlank()) append("  - 参数：`").append(e.args.replace("`", "'").replace("\n", " ")).append("`\n")
                                if (e.preview.isNotBlank()) append("\n```\n").append(e.preview).append("\n```\n")
                            }
                        }
                    }
                }
            }.trimEnd()
        } + "\n"

    fun txt(list: List<Conversation>, user: String, assistant: String, untitled: String,
            tz: TimeZone = TimeZone.getDefault(), full: Boolean = false): String =
        list.joinToString("\n\n==========\n\n") { c ->
            buildString {
                append(title(c, untitled)).append("\n").append(time(c.createdAt, tz)).append("\n")
                c.messages.forEach { m ->
                    append("\n[").append(if (m.role == Role.USER) user else assistant).append(" ").append(time(m.createdAt, tz)).append("]\n")
                    append(text(m)).append("\n")
                    if (full) {
                        val th = thinking(m)
                        if (th.isNotBlank()) append("\n[思考过程]\n").append(th).append("\n")
                        val steps = stepsOf(m)
                        if (steps.isNotEmpty()) {
                            append("\n[工具调用 ").append(steps.size).append(" 步]\n")
                            steps.forEachIndexed { i, s ->
                                append(i + 1).append(". [").append(statusLabel(s.status)).append("] ")
                                    .append(s.title.ifBlank { s.tool })
                                if (s.result.isNotBlank()) append(" — ").append(s.result)
                                append("\n")
                                if (s.lead.isNotBlank()) append("   调用前思考：").append(s.lead.replace("\n", " ")).append("\n")
                                if (s.args.isNotBlank()) append("   参数：").append(s.args).append("\n")
                                if (s.detail.isNotBlank() && s.tool !in EDIT_TOOLS) append("   详情：\n").append(s.detail).append("\n")
                            }
                        }
                        val edits = editsOf(m)
                        if (edits.isNotEmpty()) {
                            append("\n[文件修改记录 ").append(edits.size).append(" 条]\n")
                            edits.forEach { e ->
                                append("- [").append(statusLabel(e.status)).append("] ").append(e.file).append("：").append(e.result.ifBlank { e.title }).append("\n")
                                if (e.args.isNotBlank()) append("  参数：").append(e.args).append("\n")
                                if (e.preview.isNotBlank()) append("  修改详情：\n").append(e.preview).append("\n")
                            }
                        }
                    }
                }
            }.trimEnd()
        } + "\n"

    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun json(list: List<Conversation>, version: String, now: Long): String = json.encodeToString(ExportFile.serializer(), ExportFile(
        version = version, exportedAt = now,
        conversations = list.map { c ->
            ExportConversation(c.id, c.title, c.createdAt, c.updatedAt, c.messages.map { m ->
                val edits = editsOf(m)
                ExportMessage(
                    role = if (m.role == Role.USER) "user" else "assistant",
                    content = text(m),
                    time = m.createdAt,
                    model = m.modelName,
                    thinking = thinking(m).takeIf { it.isNotBlank() },
                    steps = stepsOf(m),
                    filesTouched = filesTouched(edits),
                    edits = edits,
                    interrupted = m.interrupted,
                    error = m.error,
                    stop = m.agentStop,
                    outputChars = m.outputChars,
                    outputMs = m.outputMs,
                    totalMs = m.totalMs,
                    finishedAt = finishedAt(m.createdAt, m.totalMs),
                    versions = versionsOf(m),
                )
            })
        },
    ))

    /** 3.7.152：完整 Markdown 导出（思考过程 + 工具步骤 + 文件修改记录）。 */
    fun fullMarkdown(list: List<Conversation>, user: String, assistant: String, untitled: String, tz: TimeZone = TimeZone.getDefault()): String =
        markdown(list, user, assistant, untitled, tz, full = true)

    /** 3.7.152：完整 JSON 导出（与 json() 同结构，已包含 thinking/steps/filesTouched/edits）。 */
    fun fullJson(list: List<Conversation>, version: String, now: Long): String = json(list, version, now)

    /** File name: the title of a single conversation (safe characters), else IRIDIS-chats-<n>-<time>. */
    fun fileName(list: List<Conversation>, format: Format, now: Long, untitled: String, tz: TimeZone = TimeZone.getDefault()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).apply { timeZone = tz }.format(Date(now))
        val base = if (list.size == 1) title(list[0], untitled).replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").take(40).trim().ifEmpty { "IRIDIS-chat" } + "-" + stamp
        else "IRIDIS-chats-${list.size}-$stamp"
        val suffix = if (format == Format.FULL_MD || format == Format.FULL_JSON) "-full" else ""
        return base + suffix + "." + format.ext
    }
}
