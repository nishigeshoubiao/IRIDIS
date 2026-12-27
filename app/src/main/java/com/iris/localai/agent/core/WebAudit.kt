package com.iris.localai.agent.core

/**
 * 3.7.154：HTML/SVG 静态检查（不执行 JS），专门抓小模型改网页最容易留下的两类结构问题：
 *  - 同一个 id 出现多次（例如先插入一套 leg-left/leg-right，后面又补一条同 id 的腿，浏览器只认第一个）；
 *  - @keyframes / 类选择器露在 <style> 标签外面，或关键帧同名重复定义。
 * 这些问题不一定触发脚本错误，模型也常不打开预览，但会让动画错位/失效。这里的结果会附在
 * write/edit 的工具结果下面，让模型在本批内自己清理；每批开始也会把当前文件的问题再提醒一次。
 */
object WebAudit {
    private val ID_ATTR = Regex("(?i)\\bid\\s*=\\s*[\"']([^\"']+)[\"']")
    private val STYLE_BLOCK = Regex("(?is)<style\\b[^>]*>.*?</style\\s*>")
    private val SCRIPT_BLOCK = Regex("(?is)<script\\b[^>]*>.*?</script\\s*>")
    private val KEYFRAME_NAME = Regex("(?i)@keyframes\\s+([A-Za-z0-9_-]+)")
    private val CSS_OUTSIDE = Regex("(?im)(?:@keyframes\\b|^[ \\t]*\\.[A-Za-z0-9_-]+\\s*\\{)")
    private val STYLE_OPEN = Regex("(?i)<style\\b")
    private val STYLE_CLOSE = Regex("(?i)</style\\s*>")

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
        return out
    }

    fun note(path: String, content: String): String = issues(path, content).joinToString("；")

    /** 附在成功 edit/write 的工具输出末尾；没有问题时返回空串，不改变原有输出。 */
    fun toolWarning(path: String, content: String): String {
        val issues = issues(path, content)
        if (issues.isEmpty()) return ""
        return "\n\n[HTML 静态检查] 发现 " + issues.joinToString("；") +
            "。请在本批内立刻用 edit 修复：重复的元素只保留一份（删除旧的那份或新插入的那份），" +
            "<style> 外的 @keyframes/CSS 移到 <style> 里或删除，重复关键帧只留一份；修完再继续汇报，不要留给用户。"
    }
}