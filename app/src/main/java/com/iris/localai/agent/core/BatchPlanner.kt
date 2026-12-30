package com.iris.localai.agent.core

import com.iris.localai.agent.tools.Plan
import com.iris.localai.agent.tools.PlanStatus
import com.iris.localai.agent.tools.PlanStep
import com.iris.localai.util.DeliverableIntent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 3.7.135：内置「分批次开发」技能的 App 侧任务拆解与分批执行提示。
 * 3.7.183：只有用户明确选择该技能才走这里；批数由模型按任务复杂度决定（简单任务允许 1 批一次写完，
 * 复杂任务最多 40 批），不再强制拆成 3–8 批。任务/上下文/汇报/错误/步骤标题的截断也按上下文动态放大。
 */
internal object BatchPlanner {
    const val MAX_STEPS = 40

    /** 规划器能看到的任务描述上限（按窗口动态放大；旧值 6000）。 */
    fun taskLimit(ctx: Int): Int = if (ctx <= 0) 6000 else (ctx.toLong() * 2).toInt().coerceIn(6000, 32000)
    fun contextLimit(ctx: Int): Int = if (ctx <= 0) 2000 else (ctx / 2).coerceIn(2000, 16000)
    fun batchTaskLimit(ctx: Int): Int = if (ctx <= 0) 1600 else (ctx / 12).coerceIn(1600, 8000)
    fun previousReportLimit(ctx: Int): Int = if (ctx <= 0) 500 else (ctx / 16).coerceIn(500, 4000)
    fun errorLimit(ctx: Int): Int = if (ctx <= 0) 200 else (ctx / 64).coerceIn(200, 1500)
    fun stepTitleLimit(ctx: Int): Int = if (ctx <= 0) 120 else (ctx / 128).coerceIn(120, 400)
    const val PLAN_SYSTEM = "你是任务规划器。只输出一个 JSON 字符串数组，不要输出解释、Markdown 或代码。"

    private val FALLBACK = listOf(
        "分析需求与现有资源，确定实现方案",
        "实现主体结构与核心功能",
        "补充细节、交互与内容",
        "运行验证并修复问题",
    )

    fun isComplex(text: String): Boolean {
        val t = text.trim()
        if (t.length >= 120) return true
        return Regex("(?i)(网页|页面|网站|html|three\\.?js|webgl|3d|三维|微缩|场景|游戏|应用|app|项目|程序|脚本|代码|重构|拆分|批量|整理|实现|开发|搭建|制作|创建|生成.*(文件|页面|场景|模型|视频)|写一个|写个|修复|改好|做一个|做个)").containsMatchIn(t)
    }

    fun title(task: String): String {
        val first = task.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        return "分批执行 · " + first.take(24).ifBlank { "任务" }
    }

    /** 3.7.144：用户只回复「继续 / 继续吧 / 还差多少」这类短句时，不能拿它当作整个任务去拆批。 */
    fun isShortContinue(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 30) return false
        return Regex("^((继续|接着)(做|写|弄|修|完成|干)?吧?|开始|重试|再来|来吧|好的?|嗯|可以|行|还差多少.*|差多少.*|进度.*|还有多少.*|完成.*了吗.*|做完了吗.*|弄完了吗.*)[。.!！?？~～\\s]*$").matches(t)
    }

    /** 3.7.150：识别 App 生成的进度直答，找“最近一次真实汇报”时跳过这些合成消息，避免层层套娃。 */
    fun isProgressAnswer(text: String): Boolean {
        val t = text.trim()
        return t.startsWith("项目总进度：") || t.startsWith("项目总进度（") ||
            t.startsWith("目前进度：") || t.startsWith("目前没有进行中的分批计划")
    }

    /** 3.7.149：从上一轮进度直答里递归剥离「目前进度/上一轮进度/最近进度说明」外壳，只留下真正的汇报正文，避免越套越深。 */
    fun extractProgressReport(raw: String): String {
        var s = raw.trim()
        var guard = 0
        while (guard++ < 8) {
            val isShell = s.startsWith("项目总进度") || s.startsWith("目前进度") || s.startsWith("目前没有进行中的分批计划")
            if (!isShell) break
            val next = when {
                s.contains("最近进度说明：") -> s.substringAfterLast("最近进度说明：").trim()
                s.contains("上一轮进度：") -> s.substringAfterLast("上一轮进度：").trim()
                s.contains("最近进度：") -> s.substringAfterLast("最近进度：").trim()
                else -> ""
            }
            if (next.isBlank() || next == s) return ""
            s = next
        }
        val kept = s.lines().map { it.trim() }.filter { line ->
            val plain = line.removePrefix("- ").trim()
            plain.isNotBlank() && !plain.startsWith("项目总进度") && !plain.startsWith("目前进度") &&
                !plain.startsWith("目前没有进行中的分批计划") && !plain.startsWith("工作区") &&
                !plain.startsWith("下一批：") && !plain.startsWith("下一步：") && !plain.startsWith("还剩：") &&
                !plain.startsWith("已完成") && !plain.startsWith("还没做") && !plain.startsWith("分批进度") &&
                !plain.startsWith("回复「继续」") && !plain.startsWith("最近进度说明") &&
                !Regex("^- (✅|🔨|⬜|⏭)").containsMatchIn(line)
        }
        val out = ArrayList<String>()
        for (l in kept) if (out.lastOrNull() != l) out.add(l)
        return out.joinToString("\n").trim()
    }

    /** 3.7.152：用户要求实际检查整个项目做到哪了（不是只问计划进度）→ 进只读审计模式，完整读项目文件后汇报。 */
    fun isAuditRequest(text: String): Boolean {
        val t = text.trim()
        if (t.length > 80) return false
        return Regex("(全部检查|全面检查|完整检查|检查一下|检查项目|检查一遍|核对一下|核对项目|盘点|看看做到哪|做到哪了|现在做到哪|做到什么程度|检查.{0,6}进度|检查.{0,6}做到)").containsMatchIn(t)
    }

    /** 3.7.147：用户只是在问进度（还差多少 / 做完了吗 ），直接按计划和已有汇报回答，不要调用 read/browser/图片理解。 */
    fun isProgressQuestion(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 40) return false
        return Regex("(还差多少|差多少|还剩(多少|什么|哪)|还有多少|做到哪|进度|完成.{0,6}(吗|么|情况)|做完了吗|弄完了吗|完成了什么|做了什么|到什么程度|怎么样[?？]?$)").containsMatchIn(t)
    }

    /** 真正表示「接着做」的命令；问进度（还差多少/做完了吗）不算，避免误触发新一轮分批。 */
    fun isResumeCommand(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 20) return false
        return Regex("^((继续|接着)(做|写|弄|修|完成|干)?吧?|开始|重试|再来|来吧)[。.!！?？~～\\s]*$").matches(t)
    }

    // 3.7.144：模型在只看到「继续吧」或提示不足时容易输出这类放之四海皆准的通用流程步骤。
    private val GENERIC_HINTS = listOf(
        "明确目标", "前置需求分析", "梳理结构", "拆分内容块", "执行第一批核心内容", "核心内容处理",
        "后续内容补充", "补充与细化", "整合结果", "最终验证", "分析需求与现有资源", "实现主体结构与核心功能",
        "补充细节、交互与内容", "运行验证并修复问题", "确定实现方案",
    )

    fun looksGeneric(steps: List<String>): Boolean {
        if (steps.isEmpty()) return true
        val hits = steps.count { s -> GENERIC_HINTS.any { s.contains(it) } }
        return hits * 2 >= steps.size
    }

    fun planningPrompt(task: String, context: String = "", contextTokens: Int = 0): String = buildString {
        append("请分析下面这个任务，按任务复杂度决定拆成几个顺序执行、每批都能独立完成并验证的批次：简单任务允许只出 1 批一次写完，复杂任务再拆成多批（最多 ${MAX_STEPS} 批）。\n")
        append("要求：\n")
        append("0. 任务里的「全新任务/不能查记忆/不能用已有的文件/不能剽窃其他文件夹」只表示不要复用无关旧作品；本次任务的已有文件必须继续增量修改，不能规划成新建另一个文件来替代原目标。")
        if (DeliverableIntent.hasExtraDeliverables(task))
            append(" 但本次任务明确要求完整项目结构、README/task.md 或最终作品名 HTML：必须把创建 task.md、README.md 等说明/项目文件，以及主文件验证通过后另存唯一最终命名 HTML 成品副本列入交付内容，主文件保留。")
        append("\n")
        append("1. 只在任务确实复杂时按具体内容块拆分（例如场景元素/功能模块/页面段落/文件部分），每个批次写出具体要做的对象；简单页面不要硬拆成多批，大型任务也不要把全部工作塞进一批。\n")
        append("2. 每个批次用 4–${stepTitleLimit(contextTokens)} 个中文字符描述具体要做什么，能直接作为执行指令。\n")
        append("3. 只输出 JSON 字符串数组，例如 [\"批次1：...\",\"批次2：...\"]；只有一个批次时输出 [\"具体任务描述\"]，不要输出任何其他文字或代码。\n")
        append("4. 禁止只写「明确目标与前置需求分析 / 梳理结构与拆分内容块 / 执行第一批核心内容处理 / 后续内容补充与细化 / 整合结果并进行最终验证」这类通用流程套话，必须落到本任务的具体内容。\n")
        if (context.isNotBlank()) {
            append("5. 下面有已有进度/工作区上下文：只规划尚未完成的部分，不要重复已完成的内容；已有文件只做增量补充和修正。\n")
        }
        append("\n用户任务：\n").append(task.take(taskLimit(contextTokens))).append('\n')
        if (context.isNotBlank()) append("\n已有进度/工作区上下文：\n").append(context.take(contextLimit(contextTokens))).append('\n')
        append("\n现在只输出针对这个任务具体内容的 JSON 数组：")
    }.trimEnd()

    /** 容错解析：优先 JSON 数组，失败则按行解析；允许 1 批（简单任务一次写完），解析失败才用兜底步骤。 */
    fun parseSteps(raw: String, maxChars: Int = 120): List<String> {
        val cap = maxChars.coerceIn(20, 1000)
        var s = raw.replace(Regex("(?s)<think>.*?</think>"), "").replace("```json", "").replace("```", "").trim()
        val arrText = Regex("(?s)\\[.*]").find(s)?.value
        if (arrText != null) {
            runCatching {
                val el = Json.parseToJsonElement(arrText)
                val list = (el as? JsonArray)?.mapNotNull { e ->
                    val text = when (e) {
                        is JsonPrimitive -> e.content.takeIf { it != "null" }
                        is JsonObject -> (e["text"] ?: e["title"] ?: e["step"] ?: e["task"] ?: e["content"])?.let { (it as? JsonPrimitive)?.content?.takeIf { c -> c != "null" } }
                        else -> null
                    }
                    text?.let { cleanup(it, cap) }
                }.orEmpty().filter { it.length in 2..cap }.take(MAX_STEPS)
                if (list.size >= 1) return list
            }
        }
        // 3.7.137：模型返回的 JSON 数组可能被截断/引号未转义，或整段挤在一行；先按 "," 拆再按行拆。
        if (s.trimStart().startsWith("[") && s.contains("\",\"")) {
            val parts = s.trim().removePrefix("[").trim().removeSuffix("]").trim()
                .split(Regex("\"\\s*,\\s*\"|\\]\\s*,\\s*\\[")).mapNotNull { cleanup(it, cap) }
                .filter { it.length in 2..cap && !looksLikeNoise(it) }.distinct().take(MAX_STEPS)
            if (parts.size >= 1) return parts
        }
        val lines = s.lines().mapNotNull { cleanup(it, cap) }
            .filter { it.length in 2..cap && !looksLikeNoise(it) }
            .distinct().take(MAX_STEPS)
        return if (lines.size >= 1) lines else FALLBACK
    }

    private fun cleanup(line: String, maxChars: Int = 120): String? {
        var t = line.trim().trim('[', ']', '"', '\'', ',', '，', ' ')
        t = t.replace(Regex("^[\\s>*•\\-]+"), "")
        t = t.replace(Regex("^\\d+\\s*[.、)）:：]\\s*"), "")
        t = t.replace(Regex("^\\[(x|X| |~|-)]\\s*"), "")
        t = t.replace(Regex("^\\*\\*|\\*\\*$"), "").trim()
        if (t.isEmpty() || t.length > maxChars) return null
        return t
    }

    private fun looksLikeNoise(t: String): Boolean =
        t.startsWith("#") || t.startsWith("{") || t.startsWith("[") || t.startsWith("```") ||
            t.endsWith(":") || t.endsWith("：") ||
            Regex("(?i)(<!doctype|<html|<script|function\\s*\\(|import\\s+|const\\s+|let\\s+|var\\s+|批次编号|步骤说明)").containsMatchIn(t)

    fun plan(title: String, steps: List<String>, current: Int, contextTokens: Int = 0): Plan {
        val stepCap = stepTitleLimit(contextTokens)
        val titleCap = (stepCap / 2).coerceIn(60, 200)
        val safe = steps.take(MAX_STEPS).map { it.take(stepCap) }
        val allDone = current >= safe.size
        val list = safe.mapIndexed { i, text ->
            PlanStep(text, if (allDone || i < current) PlanStatus.DONE else if (i == current) PlanStatus.DOING else PlanStatus.TODO)
        }
        return Plan(title = title.take(titleCap), steps = list, updatedAt = System.currentTimeMillis())
    }

    /** 3.7.146：本地模型常把批次提示词（【分批次执行…】/总目标/本批任务…）原样复述进回答，展示前去掉。 */
    fun stripEcho(text: String): String {
        if (text.isBlank()) return text
        var t = text.replace(Regex("(?m)^\\s*【分批次执行[^】]*】\\s*\\n?"), "")
        t = t.replace(Regex("(?m)^\\s*(总目标|本批任务要求|本批任务|本批要求|上一批实际完成)[：:][^\\n]*\\n?"), "")
        return t.trim()
    }

    /** 3.7.146：给已有网页文件生成行号索引（HTML 注释/函数/关键常量），让模型直接 edit 指定行，不用分段读完整份文件。 */
    fun fileOutline(rel: String, lines: List<String>): String {
        val marks = ArrayList<String>()
        lines.forEachIndexed { i, raw ->
            val t = raw.trim()
            if (t.length !in 4..120) return@forEachIndexed
            val hit = t.startsWith("<!--") || t.startsWith("//") ||
                Regex("(?i)^(function\\s+[A-Za-z0-9_$]+|(?:const|let|var)\\s+[A-Za-z0-9_$]+\\s*=|class\\s+[A-Za-z0-9_$]+|<script|</script>|<style|</style>|id=\"|data-[a-z-]+)").containsMatchIn(t)
            if (hit) marks.add("第${i + 1}行 ${t.take(90)}")
        }
        if (marks.isEmpty()) return ""
        return rel + "（${lines.size} 行）关键行：\n" + marks.take(36).joinToString("\n")
    }

    fun batchPrompt(task: String, steps: List<String>, index: Int, previousReport: String, lastError: String?, contextTokens: Int = 0): String = buildString {
        append("【分批次执行 · 第 ").append(index + 1).append("/").append(steps.size).append(" 批：").append(steps[index]).append("】\n")
        append("总目标：").append(task.take(batchTaskLimit(contextTokens))).append("\n")
        append("本批任务：").append(steps[index]).append("\n")
        if (previousReport.isNotBlank()) append("上一批实际完成：").append(previousReport.take(previousReportLimit(contextTokens))).append("\n")
        append("本批要求：\n")
        append("0. 优先级最高：任务文本里的「全新任务 / 不能查记忆 / 不能用已有的文件 / 不能剽窃其他文件夹」只是评分防作弊要求，针对的是不要复用以前无关的旧作品；绝不禁止你继续修改自己在本次任务中已经创建的文件。用户说「继续」时，必须在工作区已有原文件上用 edit 补全剩余内容，禁止拒绝修改已有文件，更禁止另建第二个 HTML 或换新文件名来替代当前目标重开一页。")
        if (DeliverableIntent.hasExtraDeliverables(task))
            append("但本次任务明确要求完整项目结构、README/task.md 或最终作品名 HTML：允许并必须创建 task.md、README.md 等说明/项目文件，以及主文件完成并验证后另存唯一一个最终作品名 HTML 成品副本；主文件必须保留，不要拿副本替代主文件，也不要把这个例外当成另建其它变体的借口。")
        append("\n")
        append("1. 只完成本批任务，不要提前做后面的批次，也不要整页重写/重复已有内容；如果发现目标代码已经存在或明显属于后续批次（例如路面积水/涟漪写在批次1），跳过它并在汇报里说明「已存在，跳过」，绝对不要重复插入；工作区里已存在的文件只能用 read/edit 修改，禁止用 write 覆盖或整页重写（write 会被拒绝，白生成几千字）；只有工作区里不存在的新文件才用 write；如果目标 HTML 已存在，本批工具会移除 write，只能用 edit 修改原文件，绝不能声称「没有现成文件」或要求用户手动创建文件、手动粘贴代码、重新启用 write；写入的 content/new 只放纯代码，不要带 ``` 围栏，也不要把完成汇报写进文件。每次按完整函数/完整结构块写入，不要按行数硬切；内容多可多次 edit 插入到标记前，截断后自动用 write(path=\"文件名\", append=true, content=\"剩余代码\") 续写（append=true 写在 content 前面）；缺 import/缺一行就用 edit(path=\"文件名\", line=1, new=\"代码\") 插入，不要重建整个文件。\n")
        append("2. 不要复述任务提示词或每次重复同一段开场白（不要输出「【分批次执行…】」「本批任务要求：…」），直接调用工具开始操作。修改已有文件不要从头读到尾：先看下方行号索引，按需 read(path=\"文件名\", offset=目标行-5, limit<=30) 读要改的片段（只拦截重复读取完全相同区间的死循环）。改完一处就继续下一处 edit；所有 edit 成功后直接汇报本批完成，不要为了“验证”再整页读取或重复打开同一页面。\n")
        append("3. 完成后停止调用工具，用 1–3 句话汇报本批实际完成和验证的结果；不要在聊天正文里贴整页代码，不要只写下一步计划或问要不要继续。\n")
        append("4. 进度由 App 自动推进：不要调用 plan 工具，也不要输出 [GOAL_DONE]。\n")
        if (!lastError.isNullOrBlank()) append("5. 上一轮本批失败/没有进展：").append(lastError.take(errorLimit(contextTokens))).append("。这次必须直接用 edit 完成剩余修改，不要再读完整份文件或只输出文字。\n")
    }.trimEnd()

    fun firstOpen(plan: Plan?): Int {
        if (plan == null) return 0
        val i = plan.steps.indexOfFirst { it.status != PlanStatus.DONE && it.status != PlanStatus.SKIPPED }
        return if (i >= 0) i else plan.steps.size
    }
}
