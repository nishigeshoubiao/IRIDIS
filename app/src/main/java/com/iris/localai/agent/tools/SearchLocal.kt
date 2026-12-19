package com.iris.localai.agent.tools

import com.iris.localai.agent.core.*
import com.iris.localai.agent.web.*
import com.iris.localai.agent.workspace.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * 2.2.2 `search_local`: one local search over the workspace files, the knowledge folder and past
 * chats (the former search_files / kb_search / recall), so every model sees the same 9 tools.
 */
object SearchLocalTool : AgentTool {
    override val group = ToolGroup.FILES
    override val name = "search_local"
    override val label = "本地搜索"
    override val description = "只查本机资料：工作区文件、知识库和过去的聊天记录（不查网络；查网上信息/新闻/百科/事实请用网页搜索）"
    override val promptLine = "search_local(query): ONLY search the user's own files, knowledge folder and past chats — NOT the web or general knowledge; for anything online, news, facts or unknown use web_search"
    override val risk = ToolRisk.READ

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        val q = Args.str(args, "query", "q", "text", "keywords", "pattern")?.trim() ?: throw IllegalArgumentException("缺少参数 query")
        if (q.isEmpty()) throw IllegalArgumentException("query 不能为空")
        val a = buildJsonObject { put("query", JsonPrimitive(q)) }
        val parts = ArrayList<Pair<String, ToolResult>>()
        runCatching { SearchFilesTool.run(a, env) }.getOrNull()?.let { parts += "Files" to it }
        if (env.knowledge != null) runCatching { KbSearchTool.run(a, env) }.getOrNull()?.let { parts += "Knowledge folder" to it }
        if (env.history != null) runCatching { RecallTool.run(a, env) }.getOrNull()?.let { parts += "Past messages" to it }
        if (parts.isEmpty()) return ToolResult(false, "Error: nothing to search", "不可用")
        val out = parts.joinToString("\n\n") { (h, r) -> "## $h\n${r.output}" }
        val hits = parts.filter { it.second.ok && it.second.summary != "无结果" }
        val summary = hits.joinToString(" · ") { it.second.summary }.ifEmpty { "无结果" }
        // 3.7.51: 模型经常拿 search_local 当联网搜索用（查一个本地没有的词后反复换词重搜）。
        // 本地没找到时明确告诉它下一步该用 web_search，避免继续在本地打转。
        val note = if (hits.isEmpty())
            "\n\n(local files, knowledge folder and past chats have no match for this query. search_local ONLY searches the user's own local data — if the user is asking about something on the internet, news, facts or anything not in the user's files, do NOT search_local again: use web_search now.)"
        else ""
        return ToolResult(parts.any { it.second.ok }, capTokens(out + note, env.outputTokens), summary.take(60))
    }
}
