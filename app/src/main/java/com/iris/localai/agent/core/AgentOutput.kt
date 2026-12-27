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
    const val MAX = 8192

    /**
     * Tokens one 智能体 turn may generate: 3/8 of the context window, between [BASE] and [MAX]. A
     * user limit below [BASE] (set on purpose for speed) is kept as before.
     */
    fun maxNew(userMax: Int, contextTokens: Int): Int =
        if (userMax in 1 until BASE) userMax else (contextTokens.toLong() * 3 / 8).toInt().coerceIn(BASE, MAX)

    /**
     * 3.6.6：一次工具结果最多占多少 token。原来固定 900（按 4K 本地窗口定的），云端 64K 窗口也只给 900，
     * 读文件 / 网页总被截断。现在 = 窗口 / 16，900..8000：4K–14K 仍 900，32K 2048，64K 4096。
     */
    fun toolTokens(contextTokens: Int): Int = (contextTokens / 16).coerceIn(900, 8000)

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
            "Continue with write(path=\"$path\", content=<the remaining lines, starting right after that line>, append=true). " +
            "Write long files in parts of about 40 lines, each part its own call with append=true."

    /** Model-facing note when nothing usable arrived. */
    fun nothingNote(path: String?): String =
        "Error: your reply hit the output length limit before the content was complete, so nothing was written" +
            (path?.let { " to $it" } ?: "") + ". Write the file in parts of about 40 lines: the first with write(path, content), " +
            "each next part with append=true."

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
