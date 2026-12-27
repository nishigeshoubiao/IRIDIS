package com.iris.localai.ui.chat

import com.iris.localai.agent.core.AgentOutcome
import com.iris.localai.agent.core.AgentStep
import com.iris.localai.agent.core.AgentStop
import com.iris.localai.agent.core.StepStatus
import com.iris.localai.agent.core.WebAudit
import com.iris.localai.agent.tools.ToolEnv
import com.iris.localai.agent.web.BrowserTool
import com.iris.localai.engine.PromptMessage
import com.iris.localai.util.thinking.ThinkParser
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 3.7.155：每批网页代码最多跑 7 次工具调用；到点就交给 App 自动测试，避免一个阶段无限 edit。 */
private const val STAGE_MAX_STEPS = 7
private const val REPAIR_MAX_STEPS = 4
private const val MAX_REPAIR_ROUNDS = 2

private data class PageCheck(
    val ok: Boolean,
    val summary: String,
    val detail: String,
    val step: AgentStep,
)

private fun cleanStageText(raw: String): String {
    val t = ThinkParser.parse(raw, expectThinking = false).answer.trim()
    if (t.isBlank() || com.iris.localai.agent.core.AgentOutput.looksLikeContinueAsk(t) ||
        com.iris.localai.agent.core.AgentOutput.looksLikeHtmlOrSceneCode(t)) return ""
    return t
}

/**
 * 5 个网页批次逐个执行：每批最多 [STAGE_MAX_STEPS] 次工具调用 → App 自动做静态检查 + 浏览器打开测试
 * → 不通过就停在本批修复（最多 [MAX_REPAIR_ROUNDS] 轮），通过后才进入下一批；最后一批整合后再跑一次最终测试。
 * 任何一步不通过都返回明确的失败原因，不会静默进入下一批或返回空回复。
 */
internal suspend fun runWebBuildPipeline(
    webBuild: WebBuild.Spec,
    root: File,
    runBase: List<PromptMessage>,
    verifyEnv: ToolEnv?,
    runStage: suspend (List<PromptMessage>, Int) -> AgentOutcome,
    onStageStart: (Int, Int, String) -> Unit,
    onPlan: (Int) -> Unit,
    onSteps: (List<AgentStep>) -> Unit,
): AgentOutcome {
    val n = webBuild.stages.size
    val target = webBuild.target
    val allSteps = ArrayList<AgentStep>()
    var transcript: List<PromptMessage> = runBase
    var lastOutcome: AgentOutcome? = null
    var lastReport = ""

    suspend fun execute(prompt: String, maxSteps: Int): AgentOutcome {
        currentCoroutineContext().ensureActive()
        val input = transcript + PromptMessage(PromptMessage.USER, prompt)
        val out = runStage(input, maxSteps)
        allSteps.addAll(out.steps)
        onSteps(allSteps.toList())
        transcript = if (out.transcript.isNotEmpty()) out.transcript else input
        lastOutcome = out
        cleanStageText(out.finalText).takeIf { it.isNotBlank() }?.let { lastReport = it.takeLast(600) }
        return out
    }

    suspend fun checkPage(label: String, allowEmpty: Boolean): PageCheck {
        currentCoroutineContext().ensureActive()
        val f = File(root, target)
        val content = if (f.isFile) runCatching { f.readText(Charsets.UTF_8) }.getOrElse { "" } else ""
        val issues = if (content.isBlank()) listOf("目标文件不存在或为空") else WebAudit.issues(target, content)

        val (res, browserThrow) = if (verifyEnv != null) {
            val args = buildJsonObject {
                put("action", "open")
                put("url", target)
            }
            try {
                withContext(Dispatchers.IO) { BrowserTool.run(args, verifyEnv) } to ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to (e.message ?: e.javaClass.simpleName)
            }
        } else {
            null to "浏览器工具不可用"
        }
        val bText = res?.output.orEmpty()
        val bSummary = res?.summary.orEmpty()
        val browserError = res == null ||
            !res.ok ||
            bText.contains("[页面脚本错误]") || bText.contains("[脚本错误]") ||
            bText.contains("网页无法打开") || bSummary.contains("网页无法打开") || bSummary.contains("打开失败")
        // 第一批只是骨架，允许正文暂为空（但必须有 title 且无脚本错误）；后续批次空页面一律不算通过。
        val emptyPage = res != null && bText.contains("(empty page)") &&
            !(allowEmpty && !bText.contains("(no title)"))

        val passed = issues.isEmpty() && res != null && !browserError && !emptyPage
        val detail = buildString {
            if (issues.isNotEmpty()) {
                append("静态检查问题：\n- ").append(issues.joinToString("\n- ")).append("\n")
            } else if (content.isNotBlank()) {
                append("静态检查：未发现重复 id/游离 CSS/重复关键帧/JS 重复声明/不存在函数。\n")
            }
            when {
                res == null -> append("浏览器测试未通过：").append(browserThrow.ifBlank { "浏览器工具不可用" }).append("\n")
                browserError || emptyPage -> {
                    append("浏览器测试未通过（").append(bSummary.ifBlank { "页面错误" }).append("）：\n")
                    append(browserExcerpt(bText.ifBlank { "页面返回空内容/无法打开" })).append("\n")
                }
                else -> append("浏览器测试通过：页面可正常打开，未发现 [页面脚本错误]/空白页。\n")
            }
        }.trim()

        val summary = when {
            passed -> "无 JS 重复声明/不存在函数/重复 id，浏览器打开无脚本错误"
            issues.isNotEmpty() -> "静态检查未通过：" + issues.take(2).joinToString("；").take(90)
            emptyPage -> "浏览器打开是空页面"
            res == null -> "浏览器无法测试：" + browserThrow.take(60)
            else -> "浏览器测试未通过：" + (bSummary.ifBlank { "存在脚本错误" }).take(70)
        }
        val step = AgentStep(
            tool = "browser",
            args = "open $target",
            title = label,
            result = if (passed) "测试通过" else "测试未通过",
            status = if (passed) StepStatus.OK else StepStatus.ERROR,
            detail = detail.take(2600),
        )
        return PageCheck(passed, summary, detail, step)
    }

    fun failOutcome(stageIdx: Int, why: String): AgentOutcome {
        val title = webBuild.stages.getOrNull(stageIdx)?.title ?: "最终整合"
        val done = stageIdx.coerceIn(0, n)
        val msg = "网页还没生成完成：停在第 ${done + 1}/$n 批「$title」，自动测试未通过：$why。\n" +
            "已完成 $done 批，已写入的部分保留在工作区 $target；未通过测试前不会继续后面的批次。回复「继续」可接着修复。"
        return AgentOutcome(msg, allSteps.toList(), AgentStop.ERROR, why, transcript = transcript)
    }

    if (verifyEnv == null) {
        return AgentOutcome(
            "网页任务已识别，但当前浏览器工具不可用，无法按批打开页面测试；请先启用 browser 工具后重试。",
            emptyList(), AgentStop.ERROR, "浏览器工具不可用", transcript = runBase,
        )
    }

    for (idx in 0 until n) {
        currentCoroutineContext().ensureActive()
        val stage = webBuild.stages[idx]
        onPlan(idx)
        onStageStart(idx, n, stage.title)

        val before = WebBuild.fingerprint(root, target)
        var changed = false
        var attempt = 0
        while (attempt < 2) {
            val info = WebBuild.fileInfo(root, target)
            val symbols = File(root, target).takeIf { it.isFile }
                ?.let { runCatching { WebAudit.topLevelSymbols(it.readText(Charsets.UTF_8)) }.getOrDefault(emptyList()) }
                .orEmpty()
            val prompt = WebBuild.stagePrompt(webBuild, idx, info, retry = attempt > 0, symbols = symbols, previousPassed = idx > 0)
            val out = execute(prompt, STAGE_MAX_STEPS)
            val after = WebBuild.fingerprint(root, target)
            changed = if (idx == 0) after != null && !after.startsWith("0:") else after != null && after != before
            if (changed) break
            attempt++
            android.util.Log.w("IrisWebBuild", "stage ${idx + 1}/$n no file change attempt=$attempt err=${out.error}")
        }
        if (!changed) {
            val why = "本批没有把代码写进 $target"
            onPlan(idx)
            return failOutcome(idx, why)
        }

        var check = checkPage("测试第 ${idx + 1}/$n 批：$target", allowEmpty = idx == 0)
        allSteps += check.step
        onSteps(allSteps.toList())
        var repair = 0
        while (!check.ok && repair < MAX_REPAIR_ROUNDS) {
            repair++
            val rp = repairPrompt(idx, n, stage.title, target, check, repair, MAX_REPAIR_ROUNDS)
            execute(rp, REPAIR_MAX_STEPS)
            check = checkPage("测试第 ${idx + 1}/$n 批（第 $repair 次修复后）：$target", allowEmpty = idx == 0)
            allSteps += check.step
            onSteps(allSteps.toList())
        }
        if (!check.ok) {
            android.util.Log.w("IrisWebBuild", "stage ${idx + 1}/$n failed test: ${check.summary}")
            onPlan(idx)
            return failOutcome(idx, check.summary)
        }
        android.util.Log.i("IrisWebBuild", "stage ${idx + 1}/$n passed: ${check.summary}")
        if (idx < n - 1) onPlan(idx + 1) else onPlan(idx)
    }

    // 最后整合：补齐闭合标签后再跑一次完整测试；不通过继续退回修复，绝不把坏页面标成完成。
    WebBuild.ensureClosed(root, target)
    var finalCheck = checkPage("最终整合测试：$target", allowEmpty = false)
    allSteps += finalCheck.step
    onSteps(allSteps.toList())
    var repair = 0
    while (!finalCheck.ok && repair < MAX_REPAIR_ROUNDS) {
        repair++
        val rp = repairPrompt(n - 1, n, "整合与验证", target, finalCheck, repair, MAX_REPAIR_ROUNDS, final = true)
        execute(rp, REPAIR_MAX_STEPS)
        WebBuild.ensureClosed(root, target)
        finalCheck = checkPage("最终整合测试（第 $repair 次修复后）：$target", allowEmpty = false)
        allSteps += finalCheck.step
        onSteps(allSteps.toList())
    }
    if (!finalCheck.ok) {
        onPlan((n - 1).coerceAtLeast(0))
        val why = "最终整合测试未通过：" + finalCheck.summary
        val msg = "网页已写完 $n 批，但最终整合测试未通过：${finalCheck.summary}。\n" +
            "已写入的部分保留在工作区 $target；回复「继续」会按错误继续修复，当前不会标记为完成。"
        return AgentOutcome(msg, allSteps.toList(), AgentStop.ERROR, why, transcript = transcript)
    }
    onPlan(n)
    val info = WebBuild.fileInfo(root, target)
    val summary = buildString {
        if (lastReport.isNotBlank()) append(lastReport.takeLast(500)).append("\n\n")
        append("网页已按 ").append(n).append(" 个批次完成，每批都通过 App 静态检查和浏览器测试：").append(target)
        if (info != null) append("（").append(info.lines).append(" 行 / ").append(info.bytes).append(" 字节）")
        append("。")
    }
    return AgentOutcome(summary, allSteps.toList(), AgentStop.DONE, transcript = transcript)
}

private fun browserExcerpt(text: String): String {
    val key = listOf("[页面脚本错误]", "[脚本错误]", "网页无法打开", "(empty page)").firstOrNull { text.contains(it) }
        ?: return text.takeLast(1400)
    val i = text.indexOf(key)
    return text.substring((i - 400).coerceAtLeast(0), (i + 2000).coerceAtMost(text.length))
}

private fun repairPrompt(
    idx: Int, total: Int, stageTitle: String, target: String, check: PageCheck,
    round: Int, maxRounds: Int, final: Boolean = false,
): String = buildString {
    append("【App 自动测试未通过 · ")
    if (final) append("最终整合") else append("第 ${idx + 1}/$total 批「$stageTitle」")
    append(" · 第 $round/$maxRounds 次修复】\n")
    append("目标文件：").append(target).append("\n")
    append("测试结果：\n").append(check.detail.take(1800)).append("\n\n")
    append("现在必须修复上面的问题，只修这些问题，不新增功能：\n")
    append("1) 先 read(path=\"").append(target).append("\", offset=报错行-15, limit=30) 看对应原文；不同位置可以继续 read，不要重复读同一段。\n")
    append("2) 用 edit(path=\"").append(target).append("\", old=\"原文\", new=\"修正代码\") 只改问题行；禁止整页重写或用 write 覆盖。\n")
    append("3) JS 重复声明只保留一处并删除多余的 let/const/function；调用了不存在的函数就补上定义或改掉调用；重复 id/关键帧只留一份；<style> 外 CSS 移进 style。\n")
    append("4) 修完直接结束本轮等待 App 重新测试，不要输出「已完成」总结，也不要问用户。")
}
