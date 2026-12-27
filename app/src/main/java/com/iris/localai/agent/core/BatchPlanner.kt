package com.iris.localai.agent.core

import com.iris.localai.agent.tools.Plan
import com.iris.localai.agent.tools.PlanStatus
import com.iris.localai.agent.tools.PlanStep
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 3.7.135：持续模式 / 分批次开发技能的 App 侧任务拆解与分批执行提示。
 * 先让模型分析需求并输出 3–8 个可独立验证的批次，App 写入 PlanStore 显示进度卡片，
 * 再逐批调用 AgentLoop；每批使用干净的上下文，完成一批就自动推进进度，失败只重试当前批一次，
 * 避免本地小模型在一条超长上下文里越写越重复。
 */
internal object BatchPlanner {
    const val MAX_STEPS = 12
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

    fun planningPrompt(task: String, context: String = ""): String = buildString {
        append("请分析下面这个任务，把它按 3–8 个顺序执行、每批都能独立完成并验证的批次。\n")
        append("要求：\n")
        append("1. 按任务的具体内容块拆分（例如场景元素/功能模块/页面段落/文件部分），每个批次写出具体要做的对象；不要把全部工作塞进一批。\n")
        append("2. 每个批次用 4–40 个中文字符描述具体要做什么，能直接作为执行指令。\n")
        append("3. 只输出 JSON 字符串数组，例如 [\"批次1：...\",\"批次2：...\"]，不要输出任何其他文字或代码。\n")
        append("4. 禁止只写「明确目标与前置需求分析 / 梳理结构与拆分内容块 / 执行第一批核心内容处理 / 后续内容补充与细化 / 整合结果并进行最终验证」这类通用流程套话，必须落到本任务的具体内容。\n")
        if (context.isNotBlank()) {
            append("5. 下面有已有进度/工作区上下文：只规划尚未完成的部分，不要重复已完成的内容；已有文件只做增量补充和修正。\n")
        }
        append("\n用户任务：\n").append(task.take(6000)).append('\n')
        if (context.isNotBlank()) append("\n已有进度/工作区上下文：\n").append(context.take(2000)).append('\n')
        append("\n现在只输出针对这个任务具体内容的 JSON 数组：")
    }.trimEnd()

    /** 容错解析：优先 JSON 数组，失败则按行解析；至少 2 批，否则给通用的 4 批兜底。 */
    fun parseSteps(raw: String): List<String> {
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
                    text?.let { cleanup(it) }
                }.orEmpty().filter { it.length in 2..100 }.take(MAX_STEPS)
                if (list.size >= 2) return list
            }
        }
        // 3.7.137：模型返回的 JSON 数组可能被截断/引号未转义，或整段挤在一行；先按 "," 拆再按行拆。
        if (s.trimStart().startsWith("[") && s.contains("\",\"")) {
            val parts = s.trim().removePrefix("[").trim().removeSuffix("]").trim()
                .split(Regex("\"\\s*,\\s*\"|\\]\\s*,\\s*\\[")).mapNotNull { cleanup(it) }
                .filter { it.length in 2..100 && !looksLikeNoise(it) }.distinct().take(MAX_STEPS)
            if (parts.size >= 2) return parts
        }
        val lines = s.lines().mapNotNull { cleanup(it) }
            .filter { it.length in 2..80 && !looksLikeNoise(it) }
            .distinct().take(MAX_STEPS)
        return if (lines.size >= 2) lines else FALLBACK
    }

    private fun cleanup(line: String): String? {
        var t = line.trim().trim('[', ']', '"', '\'', ',', '，', ' ')
        t = t.replace(Regex("^[\\s>*•\\-]+"), "")
        t = t.replace(Regex("^\\d+\\s*[.、)）:：]\\s*"), "")
        t = t.replace(Regex("^\\[(x|X| |~|-)]\\s*"), "")
        t = t.replace(Regex("^\\*\\*|\\*\\*$"), "").trim()
        if (t.isEmpty() || t.length > 120) return null
        return t
    }

    private fun looksLikeNoise(t: String): Boolean =
        t.startsWith("#") || t.startsWith("{") || t.startsWith("[") || t.startsWith("```") ||
            t.endsWith(":") || t.endsWith("：") ||
            Regex("(?i)(<!doctype|<html|<script|function\\s*\\(|import\\s+|const\\s+|let\\s+|var\\s+|批次编号|步骤说明)").containsMatchIn(t)

    fun plan(title: String, steps: List<String>, current: Int): Plan {
        val safe = steps.take(MAX_STEPS).map { it.take(120) }
        val allDone = current >= safe.size
        val list = safe.mapIndexed { i, text ->
            PlanStep(text, if (allDone || i < current) PlanStatus.DONE else if (i == current) PlanStatus.DOING else PlanStatus.TODO)
        }
        return Plan(title = title.take(60), steps = list, updatedAt = System.currentTimeMillis())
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

    fun batchPrompt(task: String, steps: List<String>, index: Int, previousReport: String, lastError: String?): String = buildString {
        append("【分批次执行 · 第 ").append(index + 1).append("/").append(steps.size).append(" 批：").append(steps[index]).append("】\n")
        append("总目标：").append(task.take(1600)).append("\n")
        append("本批任务：").append(steps[index]).append("\n")
        if (previousReport.isNotBlank()) append("上一批实际完成：").append(previousReport.take(500)).append("\n")
        append("本批要求：\n")
        append("1. 只完成本批任务，不要提前做后面的批次，也不要整页重写/重复已有内容；如果发现目标代码已经存在或明显属于后续批次（例如路面积水/涟漪写在批次1），跳过它并在汇报里说明「已存在，跳过」，绝对不要重复插入；工作区里已存在的文件只能用 read/edit 修改，禁止用 write 覆盖或整页重写（write 会被拒绝，白生成几千字）；只有工作区里不存在的新文件才用 write；如果目标 HTML 已存在，本批工具会移除 write，只能用 edit 修改原文件，绝不能声称「没有现成文件」或要求用户手动创建文件、手动粘贴代码、重新启用 write；写入的 content/new 只放纯代码，不要带 ``` 围栏，也不要把完成汇报写进文件。每次写入 20–35 行，长内容分多次 edit 插入到标记前；缺 import/缺一行就用 edit(path=\"文件名\", line=1, new=\"代码\") 插入，不要重建整个文件。\n")
        append("2. 不要复述任务提示词或每次重复同一段开场白（不要输出「【分批次执行…】」「本批任务要求：…」），直接调用工具开始操作。修改已有文件不要从头读到尾：先看下方行号索引，用 read(path=\"文件名\", offset=目标行-15, limit=30) 读要改的片段；可按不同位置连续读多个报错区，只要不是重复读同一段都会放行（重复读同一段会被拒，成功 edit 后已读记录清空），禁止改用 browser 打开本地文件、下载 page_source 或搜索 127.0.0.1 来绕过读取限制。改完一处就继续下一处 edit；插入前先确认要加的图形/元素是否已有同名 id 或同类元素（例如已有 leg-left/leg-right 就修改原元素，不要再新建一份），禁止产生重复 id；JS 顶层变量/函数（let/const/function，例如 paused、statusEl、animate）全文件只能声明一次，已有就复用/修改原定义，禁止再声明一遍。如果工具结果出现 [HTML/JS 静态检查] 警告，必须立刻用 edit 修复：重复元素只保留一份，<style> 外的 @keyframes/CSS 移到 style 里或删除，重复关键帧只留一份，JS 重复声明删掉多余那份，调用了不存在的函数就补定义或改调用；修好再继续本批，不要留给用户。\n")
        append("3. 完成后停止调用工具，用 1–3 句话汇报本批实际完成和验证的结果；不要在聊天正文里贴整页代码，不要只写下一步计划或问要不要继续。每批只要改过 HTML/网页且工具列表里有 browser，就必须在本批结束前用 browser(action=\"open\", url=\"目标文件名.html\") 打开页面验证，确认没有「页面脚本错误 / 脚本错误 / 网页无法打开」，有错就 edit 修复再 open；本批没验证干净不能进入下一批，也不能声称「效果已完成/动画正常」。\n")
        append("4. 进度由 App 自动推进：不要调用 plan 工具，也不要输出 [GOAL_DONE]。\n")
        if (!lastError.isNullOrBlank()) append("5. 上一轮本批失败/没有进展：").append(lastError.take(200)).append("。这次必须直接用 edit 完成剩余修改，不要再读完整份文件或只输出文字。\n")
    }.trimEnd()

    fun firstOpen(plan: Plan?): Int {
        if (plan == null) return 0
        val i = plan.steps.indexOfFirst { it.status != PlanStatus.DONE && it.status != PlanStatus.SKIPPED }
        return if (i >= 0) i else plan.steps.size
    }
}
