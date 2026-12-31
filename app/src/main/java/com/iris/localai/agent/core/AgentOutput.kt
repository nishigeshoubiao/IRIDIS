package com.iris.localai.agent.core

import com.iris.localai.agent.tools.*
import com.iris.localai.agent.web.*
import com.iris.localai.agent.workspace.*

/**
 * Issue #11: write_file content was cut at different lengths depending on the model.
 *
 * Cause: every 智能体 turn was capped at min(最大生成长度, 1536) tokens — thinking included — and
 * [JsonRepair.extractObject] closes a string that the length limit cut off, so the call still
 * parsed and write_file saved the first part of the file and reported success. How much fitted
 * depended on the model's tokenizer (characters per token) and on how long it thought first.
 *
 * Now: the turn cap scales with the context window ([maxNew]), the engine's length stop is passed
 * on ([ModelTurn.truncated]), and a write cut off by it saves only the complete lines it received,
 * tells the model exactly where to continue with `append=true`, and says so on the step card
 * ([cutWrite]). Pure, unit-tested.
 */
object AgentOutput {
    /** 1.9.0's cap, still the floor (and the cap for a 4K window). */
    const val BASE = 1536
    /** 设置页滑杆的默认值：保持自动按上下文缩放；用户手动改成其它值时按用户设置生效。 */
    const val DEFAULT_USER_MAX = 2048
    /** [com.iris.localai.data.TokenLimit.UNLIMITED] 的哨兵值（这里不依赖 data 层）。 */
    const val UNLIMITED = 1_000_000

    /**
     * 3.7.202：一次智能体长任务结束后，估算「下一次真正会发给模型的上下文」。
     * 上一轮内部 transcript 很大不代表当前对话真的占满：只有当 [AgentLoop] 的 transcript
     * 在下一轮仍会被 [ChatViewModel.continuedAgentBase] 复用时，才按 transcript 大小显示；
     * 否则下一轮会从保存的对话重新构建提示词，应改用 [freshPromptTokens]，避免上下文胶囊
     * 停留在此前一次长任务的 100% 上。
     */
    data class NextContext(val tokens: Int, val continuesTranscript: Boolean)

    /** 下一轮用户消息至少预留的空间（「继续」等短消息 + 角色标记）。 */
    const val NEXT_USER_ALLOWANCE = 128

    fun nextContext(
        transcriptTokens: Int,
        freshPromptTokens: Int,
        contextTokens: Int,
        userMax: Int = DEFAULT_USER_MAX,
    ): NextContext {
        val fresh = freshPromptTokens.coerceAtLeast(0)
        if (contextTokens <= 0 || transcriptTokens <= 0) return NextContext(fresh, false)
        val nextMax = maxNew(userMax, contextTokens, transcriptTokens)
        val budget = (contextTokens - nextMax - 32).coerceAtLeast(contextTokens / 3)
        // 除了能塞进下一轮 budget，还必须给下一轮回复至少留出 1/4 窗口；
        // 否则上一轮 transcript 已贴近窗口上限，续聊只剩很少输出额度，会再次撞到上下文满，
        // 这时应丢弃旧 transcript，从保存的对话重新构建提示词。
        val leavesRoom = transcriptTokens.toLong() * 4 <= contextTokens.toLong() * 3
        val fits = leavesRoom && transcriptTokens + NEXT_USER_ALLOWANCE <= budget
        return if (fits) NextContext(transcriptTokens, true) else NextContext(fresh, false)
    }

    /** 3.7.208：上下文占用达到 98% 就视为已满，下一轮模型调用前直接停止并提示，不再硬挤。 */
    const val FULL_RATIO = 0.98f
    fun isContextFull(promptTokens: Int, contextTokens: Int): Boolean =
        contextTokens > 0 && promptTokens >= (contextTokens * FULL_RATIO).toInt().coerceAtLeast(1)

    /**
     * 3.7.188：智能体单轮输出额度不再有 8192 或 3/8 的人为档位，默认自动档直接使用
     * 当前剩余上下文可安全输出的额度（预留 1/4 给提示词/工具结果/系统余量）：
     * - 默认(2048)或未设置：直接使用上下文安全输出额度，等同于原来的「无限」档；
     * - 用户手动调大（>2048）：尊重用户设置，最多到上下文可安全输出的 3/4；
     * - 用户选「无限」：使用上下文可安全输出的上限（预留 1/4 给提示词/工具/系统余量）；
     * - 小于 BASE 的用户设置仍按原值保留（用户特意调小求快）。
     * 智能体循环每次调用模型都会用最新提示词重新计算，不会因为开头的固定额度在后续轮次被卡住。
     * [usedTokens] 是当前已占用的上下文估算；剩余越少，能分配的输出也越少，避免挤爆窗口。
     */
    fun maxNew(userMax: Int, contextTokens: Int, usedTokens: Int = 0): Int {
        val ctx = contextTokens.coerceAtLeast(0)
        if (ctx == 0) return if (userMax in 1 until UNLIMITED) userMax.coerceAtLeast(1) else BASE
        val used = usedTokens.coerceIn(0, ctx)
        val remaining = (ctx - used).coerceAtLeast(0)
        val floor = minOf(BASE, remaining).coerceAtLeast(1)
        // 给提示词/工具说明留 25% 窗口余量；用户设置再大也不能把剩余窗口全部吃光。
        val safeOutput = (remaining.toLong() * 3 / 4).toInt().coerceIn(floor, remaining.coerceAtLeast(1))
        return when {
            userMax >= UNLIMITED -> safeOutput
            userMax in 1 until BASE -> userMax
            userMax > DEFAULT_USER_MAX -> minOf(userMax, safeOutput).coerceAtLeast(floor)
            else -> safeOutput
        }
    }

    /**
     * 3.6.6/3.7.183：一次工具结果最多占多少 token。原来 8000 封顶，64K 窗口只有 4096，文件总被截断；
     * 现在 = 窗口 / 5，900..16000：4K–4.5K 仍 900，32K 约 6.5K，64K 约 13.1K，避免反复截断大文件。
     */
    fun toolTokens(contextTokens: Int): Int = (contextTokens / 5).coerceIn(900, 16_000)

    /** Tools whose payload is long text the model writes itself. */
    val WRITE_TOOLS = setOf("write_file", "write")

    /** What [cutWrite] keeps of [content] (complete lines only) and where the continuation starts. */
    data class Cut(val kept: String, val lines: Int, val lastLine: String)

    /**
     * The complete lines of a write the length limit cut off: everything up to the last line break
     * (the unfinished last line is dropped so `append` can continue on a fresh line). Null when not a
     * single complete line arrived.
     */
    fun cutWrite(content: String): Cut? {
        val nl = content.lastIndexOf('\n')
        if (nl < 0) return null
        val kept = content.substring(0, nl + 1)
        val lines = kept.count { it == '\n' }
        val last = kept.trimEnd('\n', '\r').substringAfterLast('\n')
        return Cut(kept, lines, last)
    }

    /** True when the call block of [answer] was never closed (the stream ended inside it). */
    fun callUnclosed(answer: String): Boolean = ToolCallParser.callEnd(answer) == null

    /** Model-facing note after a cut-off write that saved [cut]. */
    fun continueNote(path: String, cut: Cut, appended: Boolean): String =
        "Note: your reply hit the output length limit, so the content was cut off. " +
            (if (appended) "Appended" else "Saved") + " the first ${cut.lines} complete line(s) to $path; the last saved line is:\n" +
            cut.lastLine.take(200) + "\n" +
            "Continue with write(path=\"$path\", append=true, content=<the remaining complete functions / structure blocks, starting right after that line>). " +
            "Put append=true BEFORE content (append 写在 content 前面), so a length-truncated call still keeps append=true. " +
            "Write by complete function or structure block; split only where the code naturally breaks, and continue with append=true when truncated."

    /** Model-facing note when nothing usable arrived. */
    fun nothingNote(path: String?): String =
        "Error: your reply hit the output length limit before the content was complete, so nothing was written" +
            (path?.let { " to $it" } ?: "") + ". Write by complete function or structure block: the first part with write(path, content), " +
            "each next part with write(path, append=true, content=...); put append=true BEFORE content so it is not lost when the reply is truncated."

    /**
     * 3.7.123：小模型有时把整篇文件写成一个带字面 `\n` 的单行字符串（JSON 双重转义）。
     * 原文几乎没有真换行、却有大量 `\n` 时，把转义还原成真实换行/制表符/引号，避免写进
     * HTML/JS 后变成一整行坏代码。
     */
    fun repairEscapedText(content: String): String {
        if (content.length < 24) return content
        var litNl = 0
        for (i in 0 until content.length - 1) if (content[i] == '\\' && content[i + 1] == 'n') litNl++
        if (litNl < 3) return content
        val realNl = content.count { it == '\n' }
        if (realNl > litNl / 4) return content
        val sb = StringBuilder(content.length)
        var i = 0
        while (i < content.length) {
            val c = content[i]
            if (c == '\\' && i + 1 < content.length) {
                when (content[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2; continue }
                    'r' -> { sb.append('\r'); i += 2; continue }
                    't' -> { sb.append('\t'); i += 2; continue }
                    '"' -> { sb.append('"'); i += 2; continue }
                    '\'' -> { sb.append('\''); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    /**
     * 3.7.153：清理小模型写进代码文件里的 Markdown 围栏和「批次 N 已完成」汇报尾巴。
     * 实际样本（Qwen4 Q3_K）：pelican_bicycle.html 的 write content 末尾是
     * `</html>\n```\n\n来自 **批次1**：已创建 ...`，页面直接把这段字显示在画面里。
     * 对网页/代码文件：去掉开头 ```lang 围栏；HTML 截断到最后一个 </html>；其余代码在单独一行的
     * 闭合 ``` 处截断，丢掉后面的正文汇报。只处理代码扩展名，普通文本文件原样返回。
     */
    fun cleanCodeContent(path: String, content: String): String {
        val ext = path.trim().trim('"', '\'', '`').substringAfterLast('.', "").lowercase()
        if (ext !in setOf("html", "htm", "xhtml", "svg", "js", "mjs", "cjs", "css", "json", "ts", "tsx", "jsx")) return content
        var s = content.trimStart('\uFEFF')
        val open = Regex("^\\s*```[^\\n]*\\n").find(s)
        if (open != null) s = s.substring(open.range.last + 1)
        if (ext == "html" || ext == "htm" || ext == "xhtml") {
            val end = s.lastIndexOf("</html>", ignoreCase = true)
            if (end >= 0) return s.substring(0, end + "</html>".length).trimEnd() + "\n"
        }
        val close = Regex("(?m)^[ \\t]*```[A-Za-z0-9_+\\-]*[ \\t]*\\r?$").find(s)
        if (close != null && close.range.first > 0) s = s.substring(0, close.range.first)
        return s.trimEnd() + "\n"
    }

    private val CONTINUE_QUESTION = Regex(
        "(要继续(推进|做|写|生成|完善|修复|修改|删|整理|改)?吗|是否继续|需要我继续|要我继续|可以继续(推进|做|写|完善|修复)?吗|" +
            "告诉我(是否)?继续|回复[「“\"']?继续|确认后(我)?(继续|开始)|要不要我继续)"
    )
    private val PROGRESS_PLAN = Regex(
        "(下一步(计划|我|可以|需要)?|还需要继续|需要继续补充|剩余(的)?代码|剩余部分|" +
            "接下来(我)?(可以|会|将)|我可以一次性|补齐剩余|补全剩余|尚未完成|还没写完)"
    )

    /** 3.7.123：最终回答其实停在“需要继续补充…要继续推进吗？”这种中途汇报/征求同意上。 */
    fun looksLikeContinueAsk(text: String): Boolean {
        val t = text.trim()
        if (t.length < 24) return false
        if (CONTINUE_QUESTION.containsMatchIn(t)) return true
        return PROGRESS_PLAN.containsMatchIn(t) && (t.contains("继续") || t.contains("补充") || t.contains("补齐") || t.contains("补全"))
    }

    /** 3.7.123：回答像是整页 HTML/Three.js 代码（而不是简短总结），被长度截断时应改成写文件。 */
    fun looksLikeHtmlOrSceneCode(text: String): Boolean =
        text.contains("<!DOCTYPE", true) || text.contains("<html", true) || text.contains("</script>", true) ||
            (text.contains("THREE.", true) && text.length > 400)
}
