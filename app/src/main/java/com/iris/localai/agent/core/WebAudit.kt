package com.iris.localai.agent.core

/**
 * 3.7.155：HTML/SVG/JS 静态检查（只做文本扫描，不执行脚本）。
 *  - HTML/SVG：重复 id、<style> 外裸露 CSS/@keyframes、重复关键帧、style 标签未闭合；
 *  - JS：同一 <script> 顶层重复 let/const/var/function 声明（例如两次 let paused）、调用不存在的函数（例如 updateScene）。
 * 结果会附在 write/edit 工具输出末尾，并在每个网页批次开始/结束时复查；模型不修干净，批次不会通过。
 */
object WebAudit {
    private val ID_ATTR = Regex("(?i)\\bid\\s*=\\s*[\"']([^\"']+)[\"']")
    private val STYLE_BLOCK = Regex("(?is)<style\\b[^>]*>.*?</style\\s*>")
    private val SCRIPT_BLOCK = Regex("(?is)<script\\b[^>]*>.*?</script\\s*>")
    private val KEYFRAME_NAME = Regex("(?i)@keyframes\\s+([A-Za-z0-9_-]+)")
    private val CSS_OUTSIDE = Regex("(?im)(?:@keyframes\\b|^[ \\t]*\\.[A-Za-z0-9_-]+\\s*\\{)")
    private val STYLE_OPEN = Regex("(?i)<style\\b")
    private val STYLE_CLOSE = Regex("(?i)</style\\s*>")
    private val SCRIPT_OPEN = Regex("(?i)<script\\b")
    private val SCRIPT_CLOSE = Regex("(?i)</script\\s*>")

    private val JS_KEYWORDS = setOf(
        "if", "for", "while", "switch", "catch", "return", "function", "typeof", "instanceof", "new", "delete", "void",
        "await", "yield", "async", "class", "super", "import", "export", "do", "else", "try", "throw", "case", "default",
        "in", "of", "with", "this", "true", "false", "null", "undefined", "let", "const", "var", "static", "get", "set",
        "extends", "constructor"
    )
    private val JS_GLOBALS = setOf(
        "parseInt", "parseFloat", "isNaN", "isFinite", "String", "Number", "Boolean", "Array", "Object", "Math", "JSON",
        "Date", "RegExp", "Error", "TypeError", "RangeError", "Promise", "Map", "Set", "WeakMap", "WeakSet", "Symbol",
        "BigInt", "Intl", "Proxy", "Reflect", "decodeURIComponent", "encodeURIComponent", "decodeURI", "encodeURI",
        "escape", "unescape", "eval", "atob", "btoa", "setTimeout", "setInterval", "clearTimeout", "clearInterval",
        "requestAnimationFrame", "cancelAnimationFrame", "queueMicrotask", "structuredClone", "fetch", "alert", "confirm",
        "prompt", "getComputedStyle", "matchMedia", "AudioContext", "webkitAudioContext", "Image", "Audio", "Blob", "File",
        "FileReader", "URL", "URLSearchParams", "FormData", "Headers", "Request", "Response", "WebSocket", "Worker",
        "ResizeObserver", "IntersectionObserver", "MutationObserver", "Event", "CustomEvent", "DOMParser", "XMLSerializer",
        "Path2D", "OffscreenCanvas", "ImageData", "createImageBitmap", "DOMMatrix", "CSS"
    )

    private data class JsDecl(val name: String, val line: Int, val kind: String)

    fun webExt(path: String): Boolean =
        path.trim().trim('"', '\'', '`').substringAfterLast('.', "").lowercase() in setOf("html", "htm", "xhtml", "svg")

    fun issues(path: String, content: String): List<String> {
        if (!webExt(path) || content.isBlank()) return emptyList()
        val out = ArrayList<String>()
        val styleCss = STYLE_BLOCK.findAll(content).joinToString("\n") { it.value }
        val noStyle = STYLE_BLOCK.replace(content, "")
        val noScript = SCRIPT_BLOCK.replace(noStyle, "")

        val dupIds = ID_ATTR.findAll(noScript).map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
            .filter { it.value > 1 }.keys.take(6).toList()
        if (dupIds.isNotEmpty()) out += "重复 id：" + dupIds.joinToString("、") { "$it×2" }

        val kfNames = KEYFRAME_NAME.findAll(styleCss).map { it.groupValues[1].lowercase() }.toList()
        val dupKf = kfNames.groupingBy { it }.eachCount().filter { it.value > 1 }.keys.take(5).toList()
        if (dupKf.isNotEmpty()) out += "重复 @keyframes：" + dupKf.joinToString("、")

        val outside = CSS_OUTSIDE.findAll(noScript).map { it.value.trim().take(32) }.distinct().take(4).toList()
        if (outside.isNotEmpty()) out += "<style> 外有 CSS：" + outside.joinToString("、")

        val opens = STYLE_OPEN.findAll(content).count()
        val closes = STYLE_CLOSE.findAll(content).count()
        if (opens != closes) out += "<style> 标签未闭合（$opens 个开始 / $closes 个结束）"

        val sOpens = SCRIPT_OPEN.findAll(content).count()
        val sCloses = SCRIPT_CLOSE.findAll(content).count()
        if (sOpens != sCloses) out += "<script> 标签未闭合（$sOpens 个开始 / $sCloses 个结束）"

        out += jsIssues(content)
        return out
    }

    fun note(path: String, content: String): String = issues(path, content).joinToString("；")

    /** 3.7.155：文件里已有的 JS 顶层声明名，写进下一批提示，明确告诉模型不要重复 let/const/function 同名声明。 */
    fun topLevelSymbols(content: String): List<String> =
        scriptBlocks(content).flatMap { analyzeScript(it.code, it.baseLines).first }.map { it.name }.distinct().take(48)

    /** 附在成功 edit/write 的工具输出末尾；没有问题时返回空串，不改变原有输出。 */
    fun toolWarning(path: String, content: String): String {
        val issues = issues(path, content)
        if (issues.isEmpty()) return ""
        return "\n\n[HTML/JS 静态检查] 发现 " + issues.joinToString("；") +
            "。请在本批内立刻用 edit 修复：重复 id/关键帧只保留一份，<style> 外的 CSS 移进 <style> 或删除；" +
            "JS 重复声明只保留一处（删除多余的 let/const/function），调用了不存在的函数就补上定义或改掉调用；" +
            "修完等待 App 浏览器测试，不要留给用户。"
    }

    // ---------- JS 静态扫描 ----------

    private data class ScriptBlock(val openTag: String, val code: String, val baseLines: Int)

    private fun scriptBlocks(content: String): List<ScriptBlock> = SCRIPT_BLOCK.findAll(content).mapNotNull { m ->
        val raw = m.value
        val gt = raw.indexOf('>')
        if (gt < 0) return@mapNotNull null
        val openTag = raw.substring(0, gt + 1)
        if (Regex("(?i)type\\s*=\\s*[\"'](?:application/(?:ld\\+)?json|text/template)[\"']").containsMatchIn(openTag)) return@mapNotNull null
        val close = raw.lastIndexOf("</", startIndex = raw.length - 1).let { if (it > gt) it else raw.length }
        val code = raw.substring(gt + 1, close.coerceAtLeast(gt + 1))
        val codeStart = m.range.first + gt + 1
        val baseLines = content.substring(0, codeStart.coerceAtMost(content.length)).count { it == '\n' }
        ScriptBlock(openTag, code, baseLines)
    }.toList()

    private fun jsIssues(content: String): List<String> {
        val blocks = scriptBlocks(content)
        if (blocks.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val allDeclared = HashSet<String>()
        for (b in blocks) {
            val (decls, _) = analyzeScript(b.code, b.baseLines)
            decls.forEach { allDeclared += it.name }
        }
        val undefined = LinkedHashMap<String, Int>()
        for (b in blocks) {
            val stripped = stripJsNoise(b.code)
            val declaredHere = HashSet<String>()
            Regex("\\bfunction\\s+([A-Za-z_$][\\w$]*)").findAll(stripped).forEach { declaredHere += it.groupValues[1] }
            Regex("\\b(?:const|let|var)\\s+([A-Za-z_$][\\w$]*)\\s*=").findAll(stripped).forEach { declaredHere += it.groupValues[1] }
            Regex("\\bclass\\s+([A-Za-z_$][\\w$]*)").findAll(stripped).forEach { declaredHere += it.groupValues[1] }
            Regex("\\bimport\\s+\\*\\s+as\\s+([A-Za-z_$][\\w$]*)").findAll(stripped).forEach { declaredHere += it.groupValues[1] }
            Regex("\\bimport\\s+([A-Za-z_$][\\w$]*)\\s*(?:,|\\s+from)").findAll(stripped).forEach { declaredHere += it.groupValues[1] }
            Regex("\\bimport\\s*\\{([^}]*)\\}").findAll(stripped).forEach { m ->
                m.groupValues[1].split(',').forEach { part ->
                    val n = part.trim().substringAfterLast(" as ").trim()
                    if (Regex("^[A-Za-z_$][\\w$]*$").matches(n)) declaredHere += n
                }
            }
            val call = Regex("(?<![\\w$.])([A-Za-z_$][\\w$]*)\\s*\\(")
            for (m in call.findAll(stripped)) {
                val name = m.groupValues[1]
                if (name in JS_KEYWORDS || name in JS_GLOBALS || name in allDeclared || name in declaredHere) continue
                // 对象方法简写 / 函数定义：`foo() {` 不是调用。
                val closeParen = stripped.indexOf(')', m.range.last)
                if (closeParen in (m.range.last + 1)..(m.range.last + 400)) {
                    val after = stripped.substring(closeParen + 1).trimStart()
                    if (after.startsWith("{")) continue
                }
                val before = stripped.substring((m.range.first - 8).coerceAtLeast(0), m.range.first)
                if (Regex("\\b(?:new|function|class)\\s+$").containsMatchIn(before)) continue
                val line = b.baseLines + stripped.substring(0, m.range.first).count { it == '\n' } + 1
                if (name !in undefined) undefined[name] = line
            }
        }
        if (undefined.isNotEmpty()) {
            out += "JS 调用了不存在的函数：" + undefined.entries.take(5).joinToString("、") { "${it.key}（第 ${it.value} 行）" }
        }
        // 同一脚本块顶层重复声明（let/const/var/function/class 同名）。
        for (b in blocks) {
            val (decls, dupIssues) = analyzeScript(b.code, b.baseLines)
            out += dupIssues
        }
        return out
    }

    /** 返回（顶层声明列表, 重复声明问题列表）。 */
    private fun analyzeScript(code: String, baseLines: Int): Pair<List<JsDecl>, List<String>> {
        val stripped = stripJsNoise(code)
        val lines = stripped.split("\n")
        val decls = ArrayList<JsDecl>()
        var depth = 0
        lines.forEachIndexed { idx, line ->
            val lineNo = baseLines + idx + 1
            val atTop = depth == 0
            val trimmed = if (atTop) line.trim() else ""
            if (trimmed.isNotEmpty()) {
                val fn = Regex("^(?:export\\s+(?:default\\s+)?)?(?:async\\s+)?function\\s*\\*?\\s*([A-Za-z_$][\\w$]*)").find(trimmed)
                val cls = Regex("^(?:export\\s+(?:default\\s+)?)?class\\s+([A-Za-z_$][\\w$]*)").find(trimmed)
                val varDecl = Regex("^(?:export\\s+)?(let|const|var)\\s+(.+)$").find(trimmed)
                when {
                    fn != null -> decls += JsDecl(fn.groupValues[1], lineNo, "function")
                    cls != null -> decls += JsDecl(cls.groupValues[1], lineNo, "class")
                    varDecl != null -> {
                        val kind = varDecl.groupValues[1]
                        val rest = varDecl.groupValues[2].substringBefore(';')
                        for (part in splitTopLevelCommas(rest)) {
                            val name = Regex("^([A-Za-z_$][\\w$]*)").find(part.trim())?.groupValues?.getOrNull(1) ?: continue
                            decls += JsDecl(name, lineNo, kind)
                        }
                    }
                }
            }
            // 更新花括号深度（下一行是否顶层用）；忽略圆/方括号，只看代码块深度。
            for (ch in line) {
                if (ch == '{') depth++
                else if (ch == '}' && depth > 0) depth--
            }
        }
        val dupIssues = ArrayList<String>()
        decls.groupBy { it.name }.forEach { (name, list) ->
            if (list.size > 1) {
                val ls = list.map { it.line }.distinct()
                if (ls.size > 1) dupIssues += "JS 重复声明：$name（第 ${ls.take(4).joinToString("、")} 行）"
            }
        }
        return decls to dupIssues.take(6)
    }

    private fun splitTopLevelCommas(s: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var start = 0
        for (i in s.indices) {
            when (s[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    out += s.substring(start, i)
                    start = i + 1
                }
            }
        }
        out += s.substring(start)
        return out
    }

    /** 把 JS 注释、字符串、模板字符串替换成空格（保留换行与字符位置），避免把注释/字符串里的括号和名字当成代码。 */
    private fun stripJsNoise(code: String): String {
        val out = StringBuilder(code.length)
        var i = 0
        while (i < code.length) {
            val c = code[i]
            val n = if (i + 1 < code.length) code[i + 1] else '\u0000'
            when {
                c == '\'' || c == '"' || c == '`' -> {
                    val quote = c
                    out.append(' ')
                    i++
                    while (i < code.length) {
                        val x = code[i]
                        if (x == '\\' && i + 1 < code.length) {
                            out.append(' ').append(if (code[i + 1] == '\n') '\n' else ' ')
                            i += 2
                        } else if (x == quote) {
                            out.append(' '); i++; break
                        } else {
                            out.append(if (x == '\n') '\n' else ' ')
                            i++
                        }
                    }
                }
                c == '/' && n == '/' -> {
                    out.append("  ")
                    i += 2
                    while (i < code.length && code[i] != '\n') { out.append(' '); i++ }
                }
                c == '/' && n == '*' -> {
                    out.append("  ")
                    i += 2
                    while (i < code.length) {
                        if (code[i] == '*' && i + 1 < code.length && code[i + 1] == '/') {
                            out.append("  "); i += 2; break
                        }
                        out.append(if (code[i] == '\n') '\n' else ' ')
                        i++
                    }
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
