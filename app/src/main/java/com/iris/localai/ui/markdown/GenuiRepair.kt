package com.iris.localai.ui.markdown

import org.json.JSONArray
import org.json.JSONObject

/**
 * 3.7.37：本地小模型生成的 schemaJson 常见格式问题修复 + 校验。
 *  - JSFunction 的 value 字符串漏写结尾双引号；
 *  - JSExpression 的 value 直接写 this.state.x（不是合法 JSON 字符串）；
 *  - p/h2/h3 写成 props.text；
 *  - 把 children 放进 props（props.children）。
 * 修复后仍不是合法 JSON / 缺根节点 Page 时返回 null，由界面显示源码 + 重新生成按钮，避免渲染出「[显示异常]」。
 */
internal object GenuiRepair {
    fun repair(raw: String): String? {
        var s = raw.trim()
        if (s.startsWith("```")) {
            val nl = s.indexOf('\n')
            if (nl >= 0) s = s.substring(nl + 1)
            if (s.endsWith("```")) s = s.removeSuffix("```")
            s = s.trim()
        }
        val a = s.indexOf('{'); val b = s.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        s = s.substring(a, b + 1)
        s = runCatching { fixFunctionStrings(s) }.getOrDefault(s)
        s = runCatching { quoteRawValues(s) }.getOrDefault(s)
        s = runCatching { normalizeHtmlText(s) }.getOrDefault(s)
        s = runCatching { removePropsChildren(s) }.getOrDefault(s)
        s = Regex(""",\s*([}\]])""").replace(s, "$1")
        val obj = runCatching { JSONObject(s) }.getOrNull() ?: return null
        var root = obj
        if (root.optString("componentName") != "Page") {
            if (!root.has("componentName") && !root.has("children")) return null
            root = JSONObject().apply {
                put("componentName", "Page")
                put("state", JSONObject())
                put("methods", JSONObject())
                put("children", JSONArray().put(obj))
            }
        }
        if (!root.has("children")) return null
        if (root.opt("state") !is JSONObject) root.put("state", JSONObject())
        if (root.opt("methods") !is JSONObject) root.put("methods", JSONObject())
        // children 必须是数组或字符串
        val ch = root.opt("children")
        if (ch !is JSONArray && ch !is String) return null
        return root.toString()
    }

    /** 在 JSFunction 字符串漏掉结束引号时补上（扫描函数体花括号，避开字符串/注释）。 */
    private fun fixFunctionStrings(src: String): String {
        val out = StringBuilder(src.length + 16)
        var i = 0
        val fnStart = Regex(""""value"\s*:\s*"(?:async\s+)?function\b""")
        while (i < src.length) {
            val m = fnStart.find(src, i)
            if (m == null) { out.append(src, i, src.length); break }
            // m.value ends right after "function" (inside the string). Find the body { after it.
            val bodyStart = src.indexOf('{', m.range.last + 1)
            if (bodyStart < 0) { out.append(src, i, src.length); break }
            out.append(src, i, bodyStart + 1)
            var depth = 1
            var k = bodyStart + 1
            var quote: Char? = null
            var esc = false
            var blockComment = false
            var inserted = false
            while (k < src.length) {
                val c = src[k]
                if (blockComment) {
                    out.append(c)
                    if (c == '*' && k + 1 < src.length && src[k + 1] == '/') { out.append('/'); k += 2; blockComment = false } else k++
                    continue
                }
                if (quote != null) {
                    out.append(c)
                    if (esc) esc = false
                    else if (c == '\\') esc = true
                    else if (c == quote) quote = null
                    k++
                    continue
                }
                if (c == '/' && k + 1 < src.length && src[k + 1] == '*') { out.append("/*"); k += 2; blockComment = true; continue }
                if (c == '"' || c == '\'' || c == '`') { quote = c; out.append(c); k++; continue }
                if (c == '{') depth++
                out.append(c)
                k++
                if (c == '}') {
                    depth--
                    if (depth == 0) {
                        // skip whitespace, insert closing quote if missing
                        while (k < src.length && src[k].isWhitespace()) { out.append(src[k]); k++ }
                        if (k < src.length && src[k] != '"') { out.append('"'); inserted = true }
                        break
                    }
                }
            }
            if (!inserted && depth != 0) out.append('"') // unterminated function body: close string best effort
            i = k
        }
        return out.toString()
    }

    /** `"value": this.state.x` → `"value": "this.state.x"`（保留数字/布尔/null）。 */
    private fun quoteRawValues(src: String): String {
        val pattern = Regex(""""value"(\s*:\s*)([^"\{\[][^,}]*?)(?=\s*(?:,|\}))""")
        return pattern.replace(src) { m ->
            val valRaw = m.groupValues[2].trim()
            val literal = Regex("^-?\\d+(\\.\\d+)?$|^(true|false|null)$").matches(valRaw)
            if (literal) "\"value\"${m.groupValues[1]}$valRaw"
            else "\"value\"${m.groupValues[1]}${jsonQuote(valRaw)}"
        }
    }

    private fun normalizeHtmlText(src: String): String {
        val pattern = Regex("""\{"componentName"\s*:\s*"(p|h2|h3|span)"\s*,\s*"props"\s*:\s*\{\s*"text"\s*:\s*("(?:[^"\\]|\\.)*"|\{[^{}]*\})\s*\}\s*\}""")
        return pattern.replace(src) { m ->
            val tag = m.groupValues[1]
            val value = m.groupValues[2]
            if (value.startsWith("\"")) """{"componentName":"$tag","children":$value}"""
            else """{"componentName":"Text","props":{"text":$value}}"""
        }
    }

    /** 把 `"props":{"children":[...]}` 改成 `"children":[...]`（连同 props 那层花括号一起移除）。 */
    private fun removePropsChildren(src: String): String {
        val pattern = Regex(""""props"\s*:\s*\{\s*"children"\s*:""")
        val out = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val m = pattern.find(src, i)
            if (m == null) { out.append(src, i, src.length); break }
            val brace = src.indexOf('{', m.range.first)
            if (brace < 0) { out.append(src, i, src.length); break }
            out.append(src, i, brace)
            var depth = 0
            var k = brace
            var quote: Char? = null
            var esc = false
            var close = -1
            while (k < src.length) {
                val c = src[k]
                if (quote != null) {
                    if (esc) esc = false else if (c == '\\') esc = true else if (c == quote) quote = null
                    k++; continue
                }
                if (c == '"') { quote = c; k++; continue }
                if (c == '{') depth++
                else if (c == '}') {
                    depth--
                    if (depth == 0) { close = k; break }
                }
                k++
            }
            if (close < 0) { out.append(src, brace, src.length); break }
            val inside = src.substring(brace + 1, close).trim()
            out.append(inside)
            i = close + 1
        }
        return out.toString()
    }

    private fun jsonQuote(s: String): String = buildString {
        append('"')
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }
}
