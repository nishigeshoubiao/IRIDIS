package com.iris.localai.agent.tools

/**
 * 1.9.0: search/replace patch for edit_file. Tries, in order: the exact text; the text with
 * line endings normalised; a line-by-line match ignoring leading/trailing whitespace (small
 * models often get indentation wrong). The match must be unique unless [all] is set.
 * Pure, unit-tested.
 */
object EditPatch {
    sealed interface Result {
        data class Ok(val text: String, val replacements: Int, val fuzzy: Boolean) : Result
        data class Err(val message: String) : Result
    }

    fun apply(original: String, old: String, new: String, all: Boolean = false): Result {
        if (old.isEmpty()) return Result.Err("old 不能为空；要新建或整体覆盖文件请用 write_file")
        if (old == new) return Result.Err("old 与 new 相同，没有要修改的内容")

        exact(original, old, new, all)?.let { return it }

        // CRLF file, LF patch (or the other way round).
        val crlf = original.contains("\r\n")
        if (crlf || old.contains("\r\n")) {
            val o = original.replace("\r\n", "\n")
            val r = exact(o, old.replace("\r\n", "\n"), new.replace("\r\n", "\n"), all)
            if (r is Result.Ok) return r.copy(text = if (crlf) r.text.replace("\n", "\r\n") else r.text)
            if (r is Result.Err) return r
        }

        return trimmedLines(original, old, new, all)
            ?: Result.Err(notFoundMessage(original, old))
    }

    /** 3.7.125：找不到 old 时给出最接近的 1–2 行（带行号），并把模型引回 read + edit，而不是改用 write 整页重建。 */
    private fun notFoundMessage(original: String, old: String): String {
        val hint = closestLines(original, old)
        return "在文件中找不到 old 指定的文本" + (if (hint.isNotEmpty()) "（最接近的是：$hint）" else "") +
            "。不要改用 write 重建文件或新建 *_complete.html / *_fixed.html（会被拒绝）。" +
            "请用 read(path=\"该文件\", offset=报错行-15, limit=30) 看原文后，原样复制要替换的那一整行作为 old 重试 edit；" +
            "如果只是要在某行前插入代码（例如补一个缺失的 const 定义），用 edit(path=\"该文件\", line=行号, new=\"要插入的代码\") 插入，不需要 old。"
    }

    private fun closestLines(original: String, old: String): String {
        val tokens = Regex("[A-Za-z_$][A-Za-z0-9_$]{2,}|[\\u4e00-\\u9fa5]{2,}")
            .findAll(old.replace("\\n", "\n"))
            .map { it.value }
            .distinct()
            .take(80)
            .toList()
        if (tokens.isEmpty()) return ""
        val lines = original.replace("\r\n", "\n").split("\n")
        val need = maxOf(1, tokens.size / 4)
        val hits = ArrayList<Triple<Int, Int, String>>()
        lines.forEachIndexed { idx, raw ->
            val t = raw.trim()
            if (t.isEmpty() || t.length > 500) return@forEachIndexed
            val score = tokens.count { t.contains(it) }
            if (score >= need) hits.add(Triple(idx + 1, score, t))
        }
        if (hits.isEmpty()) return ""
        return hits.sortedWith(compareByDescending<Triple<Int, Int, String>> { it.second }.thenBy { it.first })
            .take(2)
            .joinToString("；") { (n, _, t) -> "第 $n 行「${t.take(140)}」" }
    }

    private fun exact(text: String, old: String, new: String, all: Boolean): Result? {
        val count = occurrences(text, old)
        if (count == 0) return null
        if (count > 1 && !all) return Result.Err("old 在文件中出现了 $count 次；请多带几行上下文使其唯一，或设置 \"all\": true 全部替换")
        val out = if (all) text.replace(old, new) else text.replaceFirst(old, new)
        return Result.Ok(out, if (all) count else 1, fuzzy = false)
    }

    fun occurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var n = 0
        var i = text.indexOf(needle)
        while (i >= 0) { n++; i = text.indexOf(needle, i + needle.length) }
        return n
    }

    /** Matches whole lines with whitespace trimmed; replaced lines keep the first line's indent. */
    private fun trimmedLines(original: String, old: String, new: String, all: Boolean): Result? {
        val nl = if (original.contains("\r\n")) "\r\n" else "\n"
        val lines = original.split(nl)
        val want = old.replace("\r\n", "\n").trim('\n').split("\n").map { it.trim() }
        if (want.all { it.isEmpty() }) return null
        val hits = ArrayList<Int>()
        var i = 0
        while (i + want.size <= lines.size) {
            if ((want.indices).all { k -> lines[i + k].trim() == want[k] }) { hits.add(i); i += want.size } else i++
        }
        if (hits.isEmpty()) return null
        if (hits.size > 1 && !all) return Result.Err("old 在文件中出现了 ${hits.size} 次（忽略缩进后）；请多带几行上下文使其唯一，或设置 \"all\": true")
        val out = ArrayList<String>(lines.size)
        var j = 0
        val newLines = if (new.isEmpty()) emptyList() else new.replace("\r\n", "\n").split("\n")
        // Re-indent: the block keeps its own relative indentation under the matched line's indent.
        val minNew = newLines.filter { it.isNotBlank() }.minOfOrNull { l -> l.takeWhile { it == ' ' || it == '\t' }.length } ?: 0
        for (h in hits) {
            while (j < h) out.add(lines[j++])
            val indent = lines[h].takeWhile { it == ' ' || it == '\t' }
            newLines.forEach { l -> out.add(if (l.isBlank()) "" else indent + l.substring(minNew)) }
            j = h + want.size
        }
        while (j < lines.size) out.add(lines[j++])
        return Result.Ok(out.joinToString(nl), hits.size, fuzzy = true)
    }
}
