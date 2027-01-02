package com.iris.localai.agent.tools

import com.iris.localai.util.DeliverableIntent
import com.iris.localai.agent.core.*
import com.iris.localai.agent.web.*
import com.iris.localai.agent.workspace.*
import com.iris.localai.knowledge.KbFormats
import com.iris.localai.util.TokenEstimator
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 3.7.1 工具拆开版（RJ 12-17 21:28 定稿，实测 Qwen3.5-4B 拆开 67% vs 合并 57%）：
 * list · read · write · edit · tidy · web（+ plan、skill、screen、generate_image、mcp_*，memory 保留，calculator 默认关）。
 *
 * 智能体看到的路径：工作区相对路径；`config/` 是只读的配置（记忆、知识库、角色、技能），
 * `models/`、`chats/`、`backup/` 不对智能体开放。纯 JVM，单测 V3070101Test。
 */
object AgentPaths {
    const val CONFIG = "config"
    /** config/ 下智能体能看到的子文件夹（只读）。 */
    val CONFIG_SUBS = listOf("memory", "knowledge", "characters", "skills")
    /** 下载/IRIDIS 里不对智能体开放的文件夹。 */
    val HIDDEN = listOf("models", "chats", "backup")

    sealed interface Target
    data class Workspace(val path: String) : Target
    /** [sub] = null → config/ 本身；[rest] = sub 之后的相对路径（"" = 该文件夹）。 */
    data class Config(val sub: String?, val rest: String) : Target
    data class Hidden(val name: String) : Target

    private val ROOT_PREFIXES = listOf("下载/IRIDIS/", "Download/IRIDIS/", "IRIDIS/")

    /**
     * 判断一个路径落在哪：工作区 / 只读 config / 不开放。[appRoot] = 下载/IRIDIS（或私有 iridis），
     * 用来识别绝对路径；[workspaceHas] = 工作区根下有没有这个名字（工作区里真有 models/ 文件夹时照常用它）。
     */
    fun classify(path: String?, sandbox: WorkspaceSandbox?, appRoot: File?, workspaceHas: (String) -> Boolean = { false }): Target {
        var p = (path ?: "").trim().trim('"', '\'', '`').replace('\\', '/')
        if (p.startsWith("/")) {
            val canon = runCatching { File(p).canonicalFile }.getOrNull()
            if (canon != null && sandbox != null && sandbox.inside(canon)) return Workspace(p)
            val root = appRoot?.let { runCatching { it.canonicalFile }.getOrNull() }
            if (canon != null && root != null && (canon.path == root.path || canon.path.startsWith(root.path + "/"))) {
                p = canon.path.removePrefix(root.path).trimStart('/')
                return fromAppRoot(p) ?: Workspace(path ?: "")
            }
            return Workspace(path ?: "")
        }
        ROOT_PREFIXES.firstOrNull { p.startsWith(it, ignoreCase = true) }?.let { pre ->
            return fromAppRoot(p.substring(pre.length)) ?: Workspace(p.substring(pre.length).removePrefix("workspace/"))
        }
        val segs = p.split('/').filter { it.isNotEmpty() && it != "." }
        if (segs.isEmpty()) return Workspace(".")
        if (segs[0] == "..") {
            // ../config/x、../models/x：工作区的上一层就是 IRIDIS 根
            return fromAppRoot(segs.drop(1).joinToString("/")) ?: Workspace(p)
        }
        if (segs[0].equals(CONFIG, ignoreCase = true)) return config(segs.drop(1))
        if (HIDDEN.any { it.equals(segs[0], ignoreCase = true) } && !workspaceHas(segs[0])) return Hidden(segs[0].lowercase())
        return Workspace(p)
    }

    private fun fromAppRoot(rel: String): Target? {
        val segs = rel.split('/').filter { it.isNotEmpty() && it != "." }
        if (segs.isEmpty()) return null
        if (segs[0].equals(CONFIG, ignoreCase = true)) return config(segs.drop(1))
        if (segs[0].equals(StorageLayout.WORKSPACE, ignoreCase = true)) return Workspace(segs.drop(1).joinToString("/").ifEmpty { "." })
        HIDDEN.firstOrNull { it.equals(segs[0], ignoreCase = true) }?.let { return Hidden(it) }
        // 旧布局的 skills/ knowledge/ characters/ 在根下：按 config 看
        CONFIG_SUBS.firstOrNull { it.equals(segs[0], ignoreCase = true) }?.let { return Config(it, segs.drop(1).joinToString("/")) }
        if (segs[0].equals("voice", ignoreCase = true)) return Hidden("models")
        return null
    }

    private fun config(rest: List<String>): Target {
        if (rest.isEmpty()) return Config(null, "")
        val sub = CONFIG_SUBS.firstOrNull { it.equals(rest[0], ignoreCase = true) } ?: return Config(rest[0], rest.drop(1).joinToString("/"))
        return Config(sub, rest.drop(1).joinToString("/"))
    }

    const val READ_ONLY = "Error: config/ is read-only for file tools. Change long-term memory only with the memory tool; the knowledge base, characters and skills are managed in the app."
    fun hidden(name: String) = "Error: $name/ is not visible to the agent (only the workspace and the read-only config/ are)."

    /** glob（* ?）→ 正则；[path] 为真时 * 不跨 /。纯函数。 */
    fun globRegex(glob: String, path: Boolean = false): Regex {
        val sb = StringBuilder("^")
        for (c in glob) when (c) {
            '*' -> sb.append(if (path) "[^/]*" else ".*")
            '?' -> sb.append('.')
            else -> sb.append(Regex.escape(c.toString()))
        }
        return Regex(sb.append('$').toString(), RegexOption.IGNORE_CASE)
    }

    fun isGlob(s: String) = s.contains('*') || s.contains('?')

    val IMAGE_EXT = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif")
    fun isImage(name: String) = name.substringAfterLast('.', "").lowercase() in IMAGE_EXT
}

/**
 * 只读的 config/ 视图：[dirs] 给每个子文件夹的真实位置（迁移前后都对），[memoryDocs] 渲染 memory/USER.md、MEMORY.md
 * （记忆内容在 memory.json 里，文件只是给人和智能体看的样子）。[appRoot] 用来认绝对路径。
 */
class ConfigView(
    val appRoot: File?,
    private val dirs: () -> Map<String, File>,
    private val memoryDocs: (() -> Map<String, String>)? = null,
) {
    fun dir(sub: String): File? = runCatching { dirs()[sub] }.getOrNull()

    /** memory/ 下的虚拟文件（USER.md、MEMORY.md）。 */
    fun memoryFiles(): Map<String, String> = runCatching { memoryDocs?.invoke() }.getOrNull().orEmpty()

    /** sub 文件夹里的 [rest]；越界 / 不存在的 sub → null。 */
    fun resolve(sub: String, rest: String): File? {
        val base = dir(sub)?.let { runCatching { it.canonicalFile }.getOrNull() } ?: return null
        val segs = rest.split('/').filter { it.isNotEmpty() && it != "." }
        if (segs.any { it == ".." }) return null
        val f = runCatching { segs.fold(base) { acc, s -> File(acc, s) }.canonicalFile }.getOrNull() ?: return null
        return if (f.path == base.path || f.path.startsWith(base.path + File.separator)) f else null
    }
}

private const val READ_MAX_BYTES = 2_000_000L

/** 结果上限 / 遍历上限（不建索引，现场扫，扫到上限就停）。 */
internal object ListLimits {
    const val ITEMS = 200
    const val HITS = 40
    const val SCAN = 5000
}

private fun ToolEnv.target(path: String?): AgentPaths.Target =
    AgentPaths.classify(path, sandbox, config?.appRoot) { n -> File(sandbox.root, n).exists() }

/** write / edit / tidy：config/ 只读，models/ chats/ 不开放。null = 可以写。 */
internal fun writeGuard(path: String?, env: ToolEnv): ToolResult? = when (val t = env.target(path)) {
    is AgentPaths.Config -> ToolResult(false, AgentPaths.READ_ONLY, "config/ 只读")
    is AgentPaths.Hidden -> ToolResult(false, AgentPaths.hidden(t.name), "不对智能体开放")
    is AgentPaths.Workspace -> null
}

/** 3.7.121：这些扩展名视为网页源文件，已有内容禁止被 write 整页覆盖（小模型重写常截断导致黑屏）。 */
private val WEB_SOURCE_EXT = setOf("html", "htm", "xhtml", "js", "mjs", "cjs", "css")

/**
 * 3.7.121：已有 HTML/JS/CSS 禁止用 write 整页覆盖（append=true 追加不受限）。
 * 返回非 null 时直接拒绝本次写入，并告诉模型改为 edit 只改报错的那一段。
 */
internal fun webOverwriteGuard(path: String, args: JsonObject, env: ToolEnv): ToolResult? {
    if (Args.bool(args, "append") == true) return null
    val clean = path.trim().trim('"', '\'', '`').substringBefore('?').substringBefore('#')
    val ext = clean.substringAfterLast('.', "").lowercase()
    if (ext !in WEB_SOURCE_EXT) return null
    val f = env.sandbox.resolve(path)
    if (f == env.sandbox.root || f.isDirectory) return null
    val rel = env.sandbox.relative(f)
    val oldSize = if (f.isFile) f.length() else (env.external?.read(rel, READ_MAX_BYTES)?.size?.toLong() ?: 0L)
    // 3.7.167：简单 SVG/2D 一次成稿的目标（如 index-2.html）是 App 明确指定的全新文件，
    // 不能被下面「修复已有网页时禁止另建变体」的规则误拦——否则模型会删旧文件来绕过。
    val allowTarget = env.webWriteTarget?.trim()?.trimStart('/')
    if (allowTarget != null && rel == allowTarget) {
        if (oldSize <= 0L) return null
        // 3.7.168：一次成稿目标已经有内容（首轮被 8192 token 截断只写了一半）时，禁止整页 write 重写；
        // 必须 append=true 续写或 edit 修局部，明确告诉模型别重新生成整页浪费算力。
        return ToolResult(
            false,
            "Error: $rel 是本次任务刚创建、已有 $oldSize 字节内容的半成品（不是旧项目文件），继续写一次成稿文件必须追加续写，禁止整页重写。\n" +
                "立即调用：write(path=\"$rel\", append=true, content=\"只写从文件末尾接下来要写的剩余代码（包含所有还没写的元素和 </svg></body></html> 闭合标签）\")。\n" +
                "注意：append=true 必须写在 content 前面，否则 content 太长被输出截断时 append 会丢失。\n" +
                "不要重新生成整页，也不要新建另一个文件；只有局部修错才用 edit(path=\"$rel\", old=\"原样复制的旧代码\", new=\"修正代码\")。",
            "请用 append=true 续写本次目标（不要新建）",
        )
    }
    // 3.7.123 / 3.7.125：用户在修已有 HTML 的报错时，禁止另起 xxx_fixed / xxx_complete / xxx_v2 等新文件整页重写
    // （小模型 edit 找不到 old 就换新文件，结果又在 8192 token 截断，原页面还是坏的）。必须 edit 原文件。
    val fixWords = Regex("(?i)(修复|修一下|修改|改一下|报错|错误|黑屏|打不开|not defined|is not a function|脚本错误|fix)")
    val derived = Regex("(?i)^(.+?)[-_](fixed|fix|new|final|copy|backup|complete|completed|updated|patched|repaired|v\\d+)(\\.html?)$")
    // 3.7.190：用户明确要求最后额外交付一个以作品名命名的独立 HTML 时，允许新建这个唯一最终成品副本
    // （文件名不能是 index 系列或明显的 fixed/copy/backup 变体；主目标仍由 allowTarget 单独处理）。
    if (oldSize <= 0L && ext in setOf("html", "htm", "xhtml") && DeliverableIntent.wantsNamedHtmlCopy(env.userText)) {
        val name = rel.substringAfterLast('/')
        val isVariant = Regex("(?i)^(.+?)[-_](fixed|fix|new|copy|backup|complete|completed|updated|patched|repaired|v\\d+)(\\.html?)$").matches(name)
        val isIndexCopy = Regex("(?i)^index(?:-\\d+)?\\.html?$").matches(name)
        if (!isVariant && !isIndexCopy) return null
    }
    if (oldSize <= 0L && ext in setOf("html", "htm", "xhtml")) {
        val name = rel.substringAfterLast('/')
        fun nonEmpty(n: String): Boolean {
            val b = env.sandbox.resolve(n)
            return b.isFile && b.length() > 0L
        }
        val derivedBase = derived.matchEntire(name)?.let { it.groupValues[1] + it.groupValues[3] }?.takeIf { nonEmpty(it) }
        val mentioned = if (fixWords.containsMatchIn(env.userText)) {
            Regex("(?i)([A-Za-z0-9_\\-./\\u4e00-\\u9fa5]+\\.html?)").find(env.userText)
                ?.value?.trim('"', '\'', '`')?.substringAfterLast('/')?.takeIf { it.isNotBlank() && nonEmpty(it) }
        } else null
        val workspaceHtmls = if (fixWords.containsMatchIn(env.userText)) runCatching {
            env.sandbox.root.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".html", true) && it.length() > 0L }
        }.getOrDefault(emptyList()) else emptyList()
        fun commonPrefix(a: String, b: String): Int {
            var i = 0
            while (i < a.length && i < b.length && a[i].lowercaseChar() == b[i].lowercaseChar()) i++
            return i
        }
        val closestBase = workspaceHtmls.filter { !it.name.equals(name, true) }
            .maxByOrNull { commonPrefix(it.name, name) }?.name
        val base = derivedBase ?: mentioned ?: closestBase
        if (base != null && !name.equals(base, true)) {
            return ToolResult(
                false,
                "Error: 不要新建 $rel 来替代已有文件 $base（用户在修复已有页面，另建新文件不会修好原页面，而且整页重写会在 8192 token 截断）。\n" +
                    "正确做法：1) browser(action=\"open\", url=\"$base\") 拿带行号的源码报错（红条含报错行 ±6 行）；" +
                    "2) read(path=\"$base\", offset=报错行-15, limit=30) 只读报错附近；" +
                    "3) 用 edit(path=\"$base\", old=\"报错原文\", new=\"修正代码\") 只改那几行；如果只是补一段缺失定义，用 edit(path=\"$base\", line=行号, new=\"要插入的代码\") 在报错行前插入，不需要 old 匹配。禁止整页重写或新建变体文件；也禁止删除 $base 来绕过限制，原文件必须保留。",
                "修复已有网页时禁止新建 $rel",
            )
        }
    }
    if (oldSize <= 0L) return null
    val content = Args.str(args, "content", "text", "data").orEmpty()
    val newSize = content.toByteArray(Charsets.UTF_8).size
    return ToolResult(
        false,
        "Error: 拒绝整页覆盖已有的网页源文件 $rel（原文件 $oldSize 字节，这次新内容 $newSize 字节）。" +
            "已有 .html/.js/.css 禁止用 write 整页重写：小模型一次写不完整会把页面改坏导致黑屏。\n" +
            "正确做法：\n" +
            "1) 只按浏览器红条给出的报错行修复：read(path=\"$rel\", offset=报错行-15, limit=30) 看上下文；\n" +
            "2) edit(path=\"$rel\", old=\"原样复制的旧代码\", new=\"修正后的代码\") 只改报错的那一段；\n" +
            "3) 只是往文件末尾追加内容才用 write(path=\"$rel\", append=true, content=\"...\")，且 append=true 放在 content 前面（不要写 content 再写 append）。\n" +
            "不要整页重写，也不要新建同名文件覆盖。",
        "拒绝整页覆盖已有网页文件",
    )
}

/** 收到哪些参数（给模型排错用）。 */
internal fun gotArgs(args: JsonObject): String =
    args.keys.joinToString(", ").ifEmpty { "无" }

/** list：列目录 / 按名字找（name 支持 * ?）/ 按内容找（contains）。工作区 + 只读 config/。 */
object ListTool : AgentTool {
    override val group = ToolGroup.FILES
    override val name = "list"
    override val label = "列出文件"
    override val description = "列出工作区和 config/（只读）的文件，按名字（* 通配）或内容查找"
    override val promptLine = "list(path?, name?, contains?): list a folder; name = pattern like *.md (searches subfolders); contains = text in files"
    override val risk = ToolRisk.READ

    private data class Item(val rel: String, val isDir: Boolean, val size: Long, val file: File?, val text: String? = null)

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        val path = Args.str(args, "path", "dir", "folder", "directory") ?: "."
        var name = Args.str(args, "name", "glob", "filename", "file_name", "pattern")?.trim()?.takeIf { it.isNotEmpty() }
        var contains = Args.str(args, "contains", "query", "text", "q", "keyword", "keywords", "content", "grep")?.trim()?.takeIf { it.isNotEmpty() }
        // 小模型把通配符塞进 contains（list(contains="*.md")）：当名字用
        if (name == null && contains != null && AgentPaths.isGlob(contains) && !contains.contains(' ')) { name = contains; contains = null }
        // pattern 不是通配符又没 contains：当内容搜
        if (name != null && !AgentPaths.isGlob(name) && contains == null && Args.str(args, "name", "glob", "filename", "file_name") == null) { contains = name; name = null }
        val t = env.target(path)
        if (t is AgentPaths.Hidden) return ToolResult(false, AgentPaths.hidden(t.name), "不对智能体开放")
        if (name == null && contains == null) return listOne(t, path, env)
        return search(t, path, name, contains, env)
    }

    private fun fmt(i: Item, rel: Boolean): String {
        val n = if (rel) i.rel else i.rel.substringAfterLast('/')
        return if (i.isDir) "$n/" else "$n  (${AgentText371.size(i.size)})"
    }

    private fun listOne(t: AgentPaths.Target, path: String, env: ToolEnv): ToolResult {
        val items: List<Item> = when (t) {
            is AgentPaths.Config -> configLevel(t, env) ?: return ToolResult(false, "Error: not a folder: $path", "不是文件夹")
            is AgentPaths.Workspace -> {
                val d = env.sandbox.resolve(t.path)
                val ext = env.external?.list(env.sandbox.relative(d)).orEmpty()
                if (!d.isDirectory && ext.isEmpty()) return if (d.isFile) ToolResult(false, "Error: $path is a file; use read", "是文件") else ToolResult(false, "Error: not a folder: $path", "不是文件夹")
                val relBase = env.sandbox.relative(d).let { if (it == ".") "" else "$it/" }
                val own = (d.listFiles() ?: emptyArray()).map { Item(relBase + it.name, it.isDirectory, if (it.isFile) it.length() else 0, it) }
                val all = own + ext.filter { e -> own.none { it.rel.substringAfterLast('/') == e.name } }.map { Item(relBase + it.name, it.isDir, it.size, null) }
                all.filter { !it.rel.substringAfterLast('/').startsWith(".") }
            }
            is AgentPaths.Hidden -> emptyList()
        }
        val sorted = items.sortedWith(compareBy({ !it.isDir }, { it.rel.lowercase() }))
        val atRoot = t is AgentPaths.Workspace && env.sandbox.resolve(t.path) == env.sandbox.root
        val configLine = if (atRoot && env.config != null) "config/  (read-only: memory, knowledge, characters, skills)" else null
        if (sorted.isEmpty() && configLine == null) return ToolResult(true, "(empty folder)", "空文件夹")
        val lines = sorted.take(ListLimits.ITEMS).map { fmt(it, false) }
        val more = if (sorted.size > ListLimits.ITEMS) "\n…and ${sorted.size - ListLimits.ITEMS} more" else ""
        val body = (if (sorted.isEmpty()) "(workspace is empty)" else lines.joinToString("\n")) + more + (configLine?.let { "\n$it" } ?: "")
        return ToolResult(true, capTokens(body, env.outputTokens), "${sorted.size} 项")
    }

    /** config/ 一层：根 = 四个子文件夹；memory = USER.md / MEMORY.md；其余 = 真实文件夹的一层。 */
    private fun configLevel(t: AgentPaths.Config, env: ToolEnv): List<Item>? {
        val cv = env.config ?: return null
        if (t.sub == null) return AgentPaths.CONFIG_SUBS.map { Item("config/$it", true, 0, cv.dir(it)) }
        if (t.sub !in AgentPaths.CONFIG_SUBS) return null
        if (t.sub == "memory") return if (t.rest.isEmpty()) cv.memoryFiles().map { (n, txt) -> Item("config/memory/$n", false, txt.toByteArray().size.toLong(), null, txt) } else null
        val d = cv.resolve(t.sub, t.rest) ?: return if (t.rest.isEmpty()) emptyList() else null
        if (!d.isDirectory) return if (t.rest.isEmpty()) emptyList() else null
        val base = "config/${t.sub}/" + t.rest.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        return (d.listFiles() ?: emptyArray()).filter { !it.name.startsWith(".") }.map { Item(base + it.name, it.isDirectory, if (it.isFile) it.length() else 0, it) }
    }

    /** 递归收集（扫到 [ListLimits.SCAN] 个就停）。 */
    private fun collect(t: AgentPaths.Target, env: ToolEnv, includeConfigAtRoot: Boolean): Pair<List<Item>, Boolean> {
        val out = ArrayList<Item>()
        var capped = false
        fun walk(dir: File, relOf: (File) -> String, inside: (File) -> Boolean) {
            if (capped) return
            dir.walkTopDown().onEnter { it == dir || (!it.name.startsWith(".") && inside(it.canonicalFile)) }.forEach { f ->
                if (f == dir || capped) return@forEach
                if (f.name.startsWith(".")) return@forEach
                if (out.size >= ListLimits.SCAN) { capped = true; return@forEach }
                out += Item(relOf(f), f.isDirectory, if (f.isFile) f.length() else 0, f)
            }
        }
        fun configSub(cv: ConfigView, sub: String, rest: String) {
            if (sub == "memory") { if (rest.isEmpty()) cv.memoryFiles().forEach { (n, txt) -> out += Item("config/memory/$n", false, txt.toByteArray().size.toLong(), null, txt) }; return }
            val d = cv.resolve(sub, rest)?.takeIf { it.isDirectory } ?: return
            val base = runCatching { cv.dir(sub)!!.canonicalFile }.getOrNull() ?: return
            walk(d, { f -> "config/$sub/" + f.canonicalFile.path.removePrefix(base.path).trimStart(File.separatorChar).replace(File.separatorChar, '/') },
                { f -> f.path == base.path || f.path.startsWith(base.path + File.separator) })
        }
        when (t) {
            is AgentPaths.Workspace -> {
                val d = env.sandbox.resolve(t.path)
                if (d.isDirectory) walk(d, { env.sandbox.relative(it) }, { env.sandbox.inside(it) })
                if (includeConfigAtRoot && d == env.sandbox.root) env.config?.let { cv -> AgentPaths.CONFIG_SUBS.forEach { configSub(cv, it, "") } }
            }
            is AgentPaths.Config -> env.config?.let { cv ->
                if (t.sub == null) AgentPaths.CONFIG_SUBS.forEach { configSub(cv, it, "") }
                else if (t.sub in AgentPaths.CONFIG_SUBS) configSub(cv, t.sub, t.rest)
            }
            is AgentPaths.Hidden -> {}
        }
        return out to capped
    }

    private fun search(t: AgentPaths.Target, path: String, name: String?, contains: String?, env: ToolEnv): ToolResult {
        if (t is AgentPaths.Workspace) {
            val d = env.sandbox.resolve(t.path)
            if (!d.isDirectory) return if (d.isFile) ToolResult(false, "Error: $path is a file; use read", "是文件") else ToolResult(false, "Error: not a folder: $path", "不是文件夹")
        }
        val (items, capped) = collect(t, env, includeConfigAtRoot = true)
        val byPath = name?.contains('/') == true
        val rx = name?.let { if (AgentPaths.isGlob(it)) AgentPaths.globRegex(it, byPath) else null }
        val named = if (name == null) items else items.filter { i ->
            val target = if (byPath) i.rel else i.rel.substringAfterLast('/')
            rx?.matches(target) ?: target.contains(name, ignoreCase = true)
        }
        if (contains == null) {
            if (named.isEmpty()) return ToolResult(true, "No files named \"$name\"" + if (capped) " (stopped after ${ListLimits.SCAN} files)" else "", "无结果")
            val lines = named.take(ListLimits.HITS).map { fmt(it, true) }
            val more = if (named.size > ListLimits.HITS) "\n…${named.size - ListLimits.HITS} more" else ""
            return ToolResult(true, capTokens(lines.joinToString("\n") + more + scanNote(capped), env.outputTokens), "${named.size} 个文件")
        }
        val hits = ArrayList<String>()
        var total = 0
        val files = HashSet<String>()
        for (i in named) {
            if (i.isDir) continue
            val text = i.text ?: i.file?.let { f -> readText(f) } ?: continue
            text.split("\n").forEachIndexed { n, line ->
                if (line.contains(contains, ignoreCase = true)) {
                    total++; files += i.rel
                    if (hits.size < ListLimits.HITS) hits.add("${i.rel}:${n + 1}: ${line.trim().take(160)}")
                }
            }
        }
        if (hits.isEmpty()) {
            // 知识库：逐字没找到时用知识库自己的检索（关键词 / 向量，含 PDF 等文字层）补一次
            val kbScope = name == null && env.knowledge != null && (t is AgentPaths.Config && (t.sub == null || t.sub == "knowledge") ||
                t is AgentPaths.Workspace && env.sandbox.resolve(t.path) == env.sandbox.root)
            if (kbScope) runCatching { KbSearchTool.run(JsonObject(mapOf("query" to JsonPrimitive(contains))), env) }.getOrNull()
                ?.takeIf { it.ok && it.summary != "无结果" }?.let { r ->
                    return ToolResult(true, "No exact matches; related passages from config/knowledge:\n" + r.output, "知识库 · " + r.summary)
                }
            return ToolResult(true, "No matches for \"$contains\"" + (name?.let { " in files named $it" } ?: "") + scanNote(capped), "无结果")
        }
        val more = if (total > hits.size) "\n…${total - hits.size} more matches" else ""
        return ToolResult(true, capTokens(hits.joinToString("\n") + more + scanNote(capped), env.outputTokens), "${files.size} 个文件 · $total 处")
    }

    private fun scanNote(capped: Boolean) = if (capped) "\n(stopped after ${ListLimits.SCAN} files; give path to narrow it)" else ""

    /** 文本文件全文；PDF / Office / EPUB / HTML 取文字层；二进制 / 过大 = null。 */
    internal fun readText(f: File): String? {
        if (!f.isFile || !f.canRead()) return null
        val max = if (KbFormats.streamable(f.name)) READ_MAX_BYTES else KbFormats.maxBytes(f.name, READ_MAX_BYTES)
        if (f.length() > max) return null
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (!bytes.take(4096).any { it == 0.toByte() }) return String(bytes, Charsets.UTF_8)
        return if (KbFormats.supported(f.name)) runCatching { KbFormats.text(f.name, bytes) }.getOrNull() else null
    }
}

/** read：读文本（offset/limit 分段）；图片交给能看图的模型；PDF/Office 取文字层。工作区 + 只读 config/。 */
object ReadTool : AgentTool {
    override val group = ToolGroup.FILES
    override val name = "read"
    override val label = "读取文件"
    override val description = "读取工作区或 config/ 里的文件（文字分段读；图片交给能看图的模型）"
    override val promptLine = "read(path, offset?, limit?): read from line offset; shows pictures if you can see images; targeted of chunks is allowed when needed, only repeating the exact same line range is blocked as a loop; prefer edit with what you already read instead of rereading the whole file, and NEVER create a new *_fixed.html to replace it"
    override val risk = ToolRisk.READ

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        val path = Args.str(args, "path", "file", "file_path", "filename", "name") ?: throw IllegalArgumentException("缺少参数 path")
        return when (val t = env.target(path)) {
            is AgentPaths.Hidden -> ToolResult(false, AgentPaths.hidden(t.name), "不对智能体开放")
            is AgentPaths.Config -> readConfig(t, path, args, env)
            is AgentPaths.Workspace -> readWorkspace(t.path, path, args, env)
        }
    }

    private fun readConfig(t: AgentPaths.Config, path: String, args: JsonObject, env: ToolEnv): ToolResult {
        val cv = env.config ?: return notFound(path, env)
        if (t.sub == null || t.rest.isEmpty()) return ToolResult(false, "Error: $path is a folder; use list", "是文件夹")
        if (t.sub == "memory") {
            val text = cv.memoryFiles().entries.firstOrNull { it.key.equals(t.rest, ignoreCase = true) }?.value
                ?: return ToolResult(false, "Error: config/memory has only USER.md and MEMORY.md", "文件不存在")
            return textPart(text.toByteArray(Charsets.UTF_8), "config/memory/${t.rest}", args, env)
        }
        val f = cv.resolve(t.sub, t.rest) ?: return notFound(path, env)
        if (f.isDirectory) return ToolResult(false, "Error: $path is a folder; use list", "是文件夹")
        if (!f.isFile) return notFound(path, env)
        if (AgentPaths.isImage(f.name)) return image(f, null, path, env)
        return fileText(f, path, args, env)
    }

    private fun readWorkspace(p: String, path: String, args: JsonObject, env: ToolEnv): ToolResult {
        val f = env.sandbox.resolve(p)
        if (f.isDirectory) return ToolResult(false, "Error: $path is a folder; use list", "是文件夹")
        if (f.isFile && f.canRead()) {
            if (AgentPaths.isImage(f.name)) return image(f, env.sandbox.relative(f), path, env)
            return fileText(f, env.sandbox.relative(f), args, env)
        }
        // 用户 / 别的 App 放进 下载/IRIDIS/workspace 的文件，经 SAF 授权读
        val bytes = env.external?.read(env.sandbox.relative(f), READ_MAX_BYTES) ?: return notFound(path, env)
        if (AgentPaths.isImage(f.name)) return ToolResult(false, "Error: this picture is only reachable through the folder grant; ask the user to attach it", "无法直接读取图片")
        return textPart(bytes, env.sandbox.relative(f), args, env)
    }

    private fun fileText(f: File, rel: String, args: JsonObject, env: ToolEnv): ToolResult {
        val max = if (KbFormats.streamable(f.name)) READ_MAX_BYTES else KbFormats.maxBytes(f.name, READ_MAX_BYTES)
        if (f.length() > max) return ToolResult(false, "Error: file too large (${f.length()} bytes)", "文件过大")
        return textPart(f.readBytes(), rel, args, env)
    }

    private fun image(f: File, rel: String?, path: String, env: ToolEnv): ToolResult {
        if (!env.vision) return ToolResult(false,
            "Error: $path is a picture (${f.length()} bytes) and the loaded model cannot see images. Tell the user to load a model that can see images (e.g. a GGUF with its mmproj), or describe the file by name only.",
            "当前模型不能看图")
        return ToolResult(true, "[picture ${rel ?: path}, ${f.length()} bytes — shown to you with this message; describe what you actually see]",
            "已交给模型看图", images = listOfNotNull(rel), seeImages = listOf(f.path))
    }

    /** 与 read_file 相同的分段（整行、按结果额度），续读提示写 read(...)。二进制文档取文字层。 */
    internal fun textPart(bytes0: ByteArray, rel: String, args: JsonObject, env: ToolEnv): ToolResult {
        var bytes = bytes0
        if (bytes.take(4096).any { it == 0.toByte() }) {
            val doc = if (KbFormats.supported(rel)) runCatching { KbFormats.text(rel, bytes) }.getOrNull() else null
            bytes = doc?.toByteArray(Charsets.UTF_8) ?: return ToolResult(false, "Error: binary file (${bytes.size} bytes), cannot show as text", "二进制文件")
        }
        val lines = String(bytes, Charsets.UTF_8).split("\n")
        // 3.7.183：删除「同一文件最多 4 次 / 连续 2 次未 edit 禁止 / 定向小读取最多 2 次」硬限制，
        // 只保留「重复读取完全相同区间」的死循环检测，避免模型为读完整文件绕路或另建 *_fixed.html。
        val offset = (Args.int(args, "offset", "start", "line", "from") ?: 1).coerceAtLeast(1)
        val limit = (Args.int(args, "limit", "lines", "count") ?: defaultLines(env)).coerceIn(1, 2000)
        val stamp = bytes.size.toString() + ":" + bytes.contentHashCode()
        val prevStamp = env.readStamps.put(rel, stamp)
        if (prevStamp != null && prevStamp != stamp) env.readRanges.remove(rel)
        // 3.7.201：offset 超过文件末尾时不再返回「第 462-461 行 / 共 461 行」这种空成功，
        // 直接告诉模型有效行号范围与末尾读取方式，避免它反复重读同一段浪费预填充。
        if (offset > lines.size) {
            val total = lines.size
            val tail = (total - 39).coerceAtLeast(1)
            return ToolResult(false,
                "Error: offset=$offset 超过了文件末尾（$rel 共 $total 行）。有效行号是 1-$total；要看末尾请用 read(path=\"$rel\", offset=$tail, limit=40)；要修改直接用 edit(path=\"$rel\", fromLine=起始行, toLine=结束行, new=\"新代码\") 按行替换/删除（line=行号 只在第 N 行前插入，不会替换原行），不要再读空范围。",
                "读取越界（$rel 共 $total 行）")
        }
        val from = (offset - 1).coerceAtMost(lines.size)
        var to = from
        var used = 0
        val budget = (env.outputTokens - 80).coerceAtLeast(100)
        while (to < lines.size && to - from < limit) {
            val t = TokenEstimator.estimate(lines[to]) + 1
            if (to > from && used + t > budget) break
            used += t; to++
        }
        val rangeKey = "$from:$to"
        val alreadyRanges = env.readRanges[rel]
        if (alreadyRanges != null && rangeKey in alreadyRanges) {
            return ToolResult(
                false,
                "Error: 已经读过 $rel 的相同区间（第 ${from + 1}-$to 行），已拦截重复读取相同区间的死循环。" +
                    "请直接用已经读到的内容 edit(path=\"$rel\", old=\"原文\", new=\"修正代码\")，" +
                    "或改写 offset/limit 读取尚未读过的区间；如果用户只是问进度，直接用计划和已有汇报回答，不要再重复读同一段。",
                "重复读取相同区间（第 ${from + 1}-$to 行），已拦截",
            )
        }
        env.readRanges.computeIfAbsent(rel) { java.util.concurrent.CopyOnWriteArrayList() }.add(rangeKey)
        val body = lines.subList(from, to).joinToString("\n")
        val partial = !(from == 0 && to == lines.size)
        val header = if (partial) "[lines ${from + 1}-$to of ${lines.size}]\n" else ""
        val times = env.reads.merge(rel, 1, Int::plus) ?: 1
        val footer = if (!partial || to >= lines.size) "" else "\n" + progressNote(rel, to, lines.size, times)
        val summary = if (partial) "第 ${from + 1}-$to 行 / 共 ${lines.size} 行" else "${lines.size} 行 · ${bytes.size} 字节"
        return ToolResult(true, capTokens(header + body, env.outputTokens) + footer, summary)
    }
}

/**
 * 3.7.1 第二包（RJ 12-17 22:24：8k 窗口下一次只读到约 40 行，模型一路 offset 往下翻到步数上限）：
 * 没读完时告诉模型文件共几行、读到第几行；同一次回复里第二次起读同一个文件，提醒它用户没要求读完全文就停下作答、
 * 并告诉用户只读了一部分。纯函数（V3070102Test）。
 */
internal fun progressNote(rel: String, readTo: Int, total: Int, times: Int): String = buildString {
    append("[文件共 ").append(total).append(" 行，已读到第 ").append(readTo).append(" 行。")
    if (times >= 2) {
        append("这次回复已经读了这个文件 ").append(times).append(" 段。用户没有要求读完全文就不要再往下翻，现在用已读到的内容回答；")
        append("全文太长时请告诉用户只读了一部分（第 1–").append(readTo).append(" 行，共 ").append(total).append(" 行）。")
        append("确实需要后面的内容再 read(path=\"").append(rel).append("\", offset=").append(readTo + 1).append(")。")
    } else {
        append("需要后面的内容：read(path=\"").append(rel).append("\", offset=").append(readTo + 1).append(")；")
        append("只读了一部分就回答时，告诉用户只读了一部分。")
    }
    append("如果当前是生成/修改文件任务且文件还没写完，不要停在这里只回答：继续 read 需要改动的片段，或直接用 edit/write(path=\"").append(rel).append("\", append=true, content=...) 把剩余内容写入文件；append=true 写在 content 前面。")
    append("这行提示不是文件内容。]")
}

/** write：新建 / 覆盖 / 追加（append=true）工作区文件；覆盖前备份，可撤销。config/ 只读。 */
object WriteTool : AgentTool {
    override val group = ToolGroup.FILES
    override val name = "write"
    override val label = "写入文件"
    override val description = "新建或追加工作区文件，append 追加到末尾；已有 HTML/JS/CSS 禁止整页覆盖（覆盖前自动备份，可撤销）"
    override val promptLine = "write(path, append?, content): 新建文件或追加；续写已有文件必须 append=true 且写在 content 前面（如 {\"path\":\"x.html\",\"append\":true,\"content\":\"剩余代码\"}）；已有 .html/.js/.css 禁止整页覆盖——修错必须用 edit(path, old, new) 只改报错行"
    override val risk = ToolRisk.WRITE

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        // 3.7.174：一次成稿的网页任务只有一个目标文件；模型漏写 path、只发 content 时直接补齐目标，
        // 不再先判失败一次、把超长 Usage 塞回上下文再让模型重新思考重写。
        val fixed = fillSingleShotWritePath(args, env.webWriteTarget)
        val path = Args.str(fixed, "path", "file", "file_path", "filename", "name", "target")
            ?: return ToolResult(false,
                "Error: write 缺少 path。下一次调用必须带 path，例如 write(path=\"文件.html\", content=\"...\")；不要只发 content。",
                "缺少参数 path")
        writeGuard(path, env)?.let { return it }
        return WriteFileTool.run(fixed, env)
    }
}

/**
 * 3.7.174：一次成稿网页任务（[webWriteTarget] 非空）中，write 只带了 content 而漏了 path 时，
 * 自动补上当前唯一的目标文件。已有 path（含别名或空字符串以外的值）或没有 content 时原样返回。
 */
internal fun fillSingleShotWritePath(args: JsonObject, webWriteTarget: String?): JsonObject {
    val target = webWriteTarget?.trim()?.trimStart('/')?.takeIf { it.isNotEmpty() } ?: return args
    if (Args.str(args, "path", "file", "file_path", "filename", "name", "target") != null) return args
    if (Args.str(args, "content", "text", "data")?.isNotBlank() != true) return args
    return JsonObject(args + ("path" to JsonPrimitive(target)))
}

private val SINGLE_SHOT_EDIT_KEYS = setOf(
    "old", "old_string", "old_text", "oldText", "old_str", "oldString", "search", "find", "before",
    "new", "new_string", "new_text", "newText", "new_str", "newString", "replace", "replacement", "content", "text", "after", "code", "insert", "body", "snippet", "value",
    "line", "insert_line", "before_line", "line_number", "at",
    "fromLine", "from_line", "startLine", "start_line", "start_line_number", "begin_line", "firstLine", "first_line",
    "toLine", "to_line", "endLine", "end_line", "end_line_number", "lastLine", "last_line",
    "delete", "delete_count", "deleteCount", "remove_lines", "delete_lines",
)

/**
 * 3.7.201：一次成稿网页任务（[webWriteTarget] 非空）中，edit/edit_file 只带了 old/new/line/fromLine
 * 等内容参数却漏写 path 时，自动补上当前唯一目标文件。没有编辑类参数时原样返回，避免误伤别的调用。
 */
internal fun fillSingleShotEditPath(args: JsonObject, webWriteTarget: String?): JsonObject {
    val target = webWriteTarget?.trim()?.trimStart('/')?.takeIf { it.isNotEmpty() } ?: return args
    if (Args.str(args, "path", "file", "file_path", "filename", "name", "target") != null) return args
    if (args.keys.none { it in SINGLE_SHOT_EDIT_KEYS && args[it]?.toString()?.isNotBlank() == true }) return args
    return JsonObject(args + ("path" to JsonPrimitive(target)))
}

/** edit：查找替换一段（old/new），或 line=N 在第 N 行前插入；修改前备份，可撤销。 */
object EditTool : AgentTool {
    override val group = ToolGroup.FILES
    override val name = "edit"
    override val label = "修改文件"
    override val description = "只改文件的一段、在某行前插入或按行号删除/替换一段（修改前自动备份，可撤销）"
    override val promptLine = "edit(path, old, new, all?): 只改文件的一段（old 原样复制要替换的文本，new 新内容，可多带几行上下文使其唯一）；或 edit(path, fromLine=A, toLine=B, new=\"新代码\") 按行号替换/删除第 A–B 行（含首尾；new 省略或空字符串=删除，删重复行/重复 import/重复整段不需要抄 old）；或 edit(path, line=N, new=\"...\") 只在第 N 行前插入新代码（不需要 old；line=N 只插入，绝不会替换或删除第 N 行，要改已有行不要用它）。old 找不到时先用 read 看报错附近并原样复制，再用 edit 重试；修已有 HTML/JS 必须用它，禁止改用 write 整页重建或新建 *_complete.html / *_fixed.html"
    override val risk = ToolRisk.WRITE

    override fun run(args0: JsonObject, env: ToolEnv): ToolResult {
        val args = fillSingleShotEditPath(args0, env.webWriteTarget)
        val path = Args.str(args, "path", "file", "file_path", "filename", "name", "target")
            ?: throw IllegalArgumentException("缺少参数 path（收到参数：${gotArgs(args)}）。正确写法：edit(path=\"文件名\", old=\"要替换的原文\", new=\"新内容\")")
        writeGuard(path, env)?.let { return it }
        return EditFileTool.run(args, env)
    }
}

/**
 * tidy：移动 / 改名（move）或删除（delete）工作区里的文件或文件夹。只限工作区；每次都先问用户
 * （设置里「允许」也照样问，「拒绝」则不跑）；删除前整份备份到 agent-undo，「撤销」可恢复。
 */
object TidyTool : AgentTool {
    override val group = ToolGroup.FILES
    override val name = "tidy"
    override val label = "整理文件"
    override val description = "移动、改名或删除工作区里的文件（每次先问你，可撤销）"
    override val promptLine = "tidy(action: move|delete, path, to?): move/rename (to = new path) or delete; user confirms; undoable"
    override val risk = ToolRisk.DELETE
    /** 删除文件夹时最多备份这么多文件 / 字节，超过就拒绝（撤销要能整份恢复）。 */
    const val MAX_FILES = 500
    const val MAX_BYTES = 100L * 1024 * 1024

    override fun permissionFor(args: JsonObject, base: Permission, env: ToolEnv): Permission =
        if (base == Permission.DENY) Permission.DENY else Permission.ASK

    fun action(args: JsonObject): String? {
        val raw = Args.str(args, "action", "op", "operation", "mode")?.trim()?.lowercase()
        return when (raw) {
            "move", "mv", "rename", "ren" -> "move"
            "delete", "del", "rm", "remove", "trash" -> "delete"
            null, "" -> if (Args.str(args, "to", "dest", "destination", "target", "new_path", "new_name") != null) "move" else null
            else -> raw
        }
    }

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        val action = action(args) ?: throw IllegalArgumentException("缺少参数 action（move 或 delete）")
        val path = Args.str(args, "path", "from", "src", "source", "file") ?: throw IllegalArgumentException("缺少参数 path")
        writeGuard(path, env)?.let { return it }
        val f = env.sandbox.resolve((env.target(path) as AgentPaths.Workspace).path)
        if (f == env.sandbox.root) return ToolResult(false, "Error: cannot $action the workspace itself", "不能整理工作区本身")
        val rel = env.sandbox.relative(f)
        if (!f.exists()) {
            val viaGrant = env.external?.read(rel, 1) != null
            return if (viaGrant) ToolResult(false, "Error: $rel was put there by another app; the agent can only move or delete files it can open directly" + (env.accessHint?.let { " ($it)" } ?: ""), "无权限整理")
            else notFound(path, env)
        }
        return when (action) {
            "move" -> move(f, rel, args, env)
            "delete" -> delete(f, rel, env)
            else -> throw IllegalArgumentException("action 只能是 move 或 delete")
        }
    }

    private fun move(f: File, rel: String, args: JsonObject, env: ToolEnv): ToolResult {
        val toArg = Args.str(args, "to", "dest", "destination", "target", "new_path", "new_name") ?: throw IllegalArgumentException("缺少参数 to")
        writeGuard(toArg, env)?.let { return it }
        var dst = env.sandbox.resolve((env.target(toArg) as AgentPaths.Workspace).path)
        // 只给新名字（不带 /）：同一文件夹里改名；目标是已有文件夹：放进去
        if (!toArg.contains('/') && !toArg.contains('\\') && !dst.isDirectory) dst = env.sandbox.resolve(File(rel).parent?.let { "$it/$toArg" } ?: toArg)
        if (dst.isDirectory) dst = File(dst, f.name)
        val dstRel = env.sandbox.relative(dst)
        if (dst.canonicalFile == f.canonicalFile) return ToolResult(false, "Error: $rel is already there", "位置相同")
        if (f.isDirectory && (dst.canonicalPath + File.separator).startsWith(f.canonicalPath + File.separator)) return ToolResult(false, "Error: cannot move a folder into itself", "不能移进自己")
        if (dst.exists()) return ToolResult(false, "Error: $dstRel already exists; pick another name (nothing is overwritten)", "目标已存在")
        dst.parentFile?.mkdirs()
        if (!f.renameTo(dst)) return ToolResult(false, "Error: could not move $rel to $dstRel", "移动失败")
        env.undo.recordMove(env.sandbox, f, dst, env.clock())
        return ToolResult(true, "OK: moved $rel to $dstRel", "已移动 $rel → $dstRel")
    }

    private fun delete(f: File, rel: String, env: ToolEnv): ToolResult {
        // 3.7.167：一次成稿生成新页面期间，绝不允许删除工作区里已有的网页文件（模型曾删除 index.html 来绕过写入拦截）。
        val ext = rel.substringAfterLast('.', "").lowercase()
        if (env.webWriteTarget != null && f.isFile && f.length() > 0L && ext in setOf("html", "htm", "xhtml")) {
            return ToolResult(false,
                "Error: 当前正在生成新页面 ${env.webWriteTarget}，禁止删除已有网页文件 $rel；请直接用 write(path=\"${env.webWriteTarget}\", content=\"...\") 写新文件，旧文件必须保留。",
                "禁止删除已有网页文件")
        }
        if (f.isFile) {
            if (f.length() > MAX_UNDO_BYTES) return ToolResult(false, "Error: file too large to delete with undo (${f.length()} bytes); ask the user to delete it in the file manager", "文件过大")
            env.undo.snapshot(env.sandbox, f, "删除", env.clock())
            if (!f.delete()) return ToolResult(false, "Error: could not delete $rel", "删除失败")
            return ToolResult(true, "OK: deleted $rel (the user can undo it)", "已删除 $rel")
        }
        val files = f.walkTopDown().onEnter { env.sandbox.inside(it.canonicalFile) }.filter { it.isFile }.take(MAX_FILES + 1).toList()
        if (files.size > MAX_FILES || files.sumOf { it.length() } > MAX_BYTES)
            return ToolResult(false, "Error: folder $rel is too big to delete with undo (over $MAX_FILES files or ${MAX_BYTES / 1048576} MB); ask the user to delete it in the file manager", "文件夹过大")
        if (files.isNotEmpty()) env.undo.snapshotBatch(env.sandbox, files, "删除", env.clock())
        if (!f.deleteRecursively()) return ToolResult(false, "Error: could not delete all of $rel", "删除未完成")
        return ToolResult(true, "OK: deleted folder $rel (${files.size} files; the user can undo it)", "已删除 $rel/ · ${files.size} 个文件")
    }
}

/** web 下载：把一个网址的文件流式写进 [target]（[onBytes] = 已下 / 总数，总数未知为 -1）。 */
fun interface WebDownloader {
    data class Result(val finalUrl: String, val bytes: Long, val contentType: String?, val fileName: String?)
    fun download(url: String, target: File, maxBytes: Long, onBytes: (Long, Long) -> Unit): Result
}

/**
 * web：query 搜网页 / url 读一页 / url + save 下载到工作区。下载在 IO 线程跑、可停止，进度写在步骤卡片上；
 * 不覆盖已有文件（重名加 (1)），可撤销。
 */
object WebTool : SuspendTool {
    override val group = ToolGroup.WEB
    override val name = "web"
    override val label = "联网"
    override val description = "搜索网页或新闻；给链接就读那一页；加 save 把文件下载到工作区"
    override val promptLine = "web(query?, url?, save?): query = search web/news; url = read the page; url + save = download into the workspace (save = folder or path)"
    override val risk = ToolRisk.NETWORK
    override val defaultPermission: Permission = Permission.ALLOW
    const val MAX_DOWNLOAD = 200L * 1024 * 1024

    fun saveArg(args: JsonObject): String? {
        val s = Args.str(args, "save", "save_as", "saveas", "download", "save_to", "dest", "destination")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when (s.lowercase()) { "false", "0", "no" -> null; "true", "1", "yes" -> "downloads/"; else -> s }
    }

    override suspend fun runSuspend(args: JsonObject, env: ToolEnv, progress: (String) -> Unit): ToolResult {
        val save = saveArg(args)
        val url = Args.str(args, "url", "link", "href")?.trim()?.takeIf { it.isNotEmpty() }
        if (save != null) {
            val u = url ?: WebSearchTool.query(args)?.trim()?.let { SearchText.asUrl(it) } ?: throw IllegalArgumentException("缺少参数 url（save 需要一个网址）")
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.runInterruptible { download(u, save, env, progress) }
            }
        }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.runInterruptible {
                if (url != null && WebSearchTool.query(args).isNullOrBlank()) WebFetchTool.run(JsonObject(mapOf("url" to JsonPrimitive(url))), env)
                else WebSearchTool.run(args, env)
            }
        }
    }

    /** 文件名：响应给的 / 网址最后一段，去掉非法字符；都没有 = download。纯函数。 */
    fun fileName(url: String, hint: String?): String {
        val raw = hint?.takeIf { it.isNotBlank() } ?: runCatching { java.net.URI(url).path }.getOrNull()?.substringAfterLast('/')?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty()
        val clean = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.')
        return clean.take(120).ifEmpty { "download" }
    }

    /** [dir]/[name] 已存在时加 (1)、(2)…，从不覆盖。 */
    fun free(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists() && !File(f.path + ".part").exists()) return f
        val dot = name.lastIndexOf('.')
        val (base, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
        var i = 1
        while (true) { f = File(dir, "$base($i)$ext"); if (!f.exists() && !File(f.path + ".part").exists()) return f; i++ }
    }

    fun download(url: String, save: String, env: ToolEnv, progress: (String) -> Unit): ToolResult {
        writeGuard(save, env)?.let { return it }
        val dl = env.downloader ?: return ToolResult(false, "Error: downloading is not available", "不可用")
        val p = (env.target(save) as AgentPaths.Workspace).path
        val dest = env.sandbox.resolve(p)
        val asDir = save.endsWith("/") || save.endsWith("\\") || dest.isDirectory || dest == env.sandbox.root
        val dir = if (asDir) dest else dest.parentFile ?: env.sandbox.root
        if (!env.sandbox.inside(dir.canonicalFile)) return ToolResult(false, "Error: outside the workspace", "越界")
        dir.mkdirs()
        val tmp = File(dir, ".iris-dl-" + System.nanoTime() + ".part")
        var last = 0L
        val r = try {
            dl.download(url, tmp, MAX_DOWNLOAD) { got, total ->
                if (got - last >= 256 * 1024 || got == total) {
                    last = got
                    progress("下载中 " + AgentText371.size(got) + if (total > 0) " / " + AgentText371.size(total) else "")
                }
            }
        } catch (e: InterruptedException) {
            tmp.delete(); throw e
        } catch (e: Exception) {
            tmp.delete()
            return ToolResult(false, "Error: download failed: ${e.message ?: e.javaClass.simpleName}", (e.message ?: "下载失败").take(40))
        }
        val target = if (asDir) free(dir, fileName(r.finalUrl, r.fileName)) else free(dir, dest.name)
        env.undo.snapshot(env.sandbox, target, "下载", env.clock())
        if (!tmp.renameTo(target)) { tmp.delete(); return ToolResult(false, "Error: could not save ${env.sandbox.relative(target)}", "保存失败") }
        val rel = env.sandbox.relative(target)
        return ToolResult(true, "OK: downloaded ${r.finalUrl} to $rel (${r.bytes} bytes${r.contentType?.let { ", $it" } ?: ""})",
            "已下载 $rel · ${AgentText371.size(r.bytes)}", images = if (AgentPaths.isImage(target.name)) listOf(rel) else emptyList())
    }
}

/** 下载器的实现：[SafeHttpClient.download]（只连公网地址、每次跳转重查），30 分钟总时限。 */
class SafeWebDownloader(private val resolve: (String) -> Array<java.net.InetAddress> = { NetGuard.systemResolver(it) }) : WebDownloader {
    override fun download(url: String, target: File, maxBytes: Long, onBytes: (Long, Long) -> Unit): WebDownloader.Result {
        val headers = mapOf("User-Agent" to SearchText.UA, "Accept" to "*/*")
        val head = target.outputStream().buffered().use { out ->
            SafeHttpClient(resolve = resolve, readTimeoutMs = 30_000, totalTimeoutMs = 30L * 60 * 1000).download(url, headers, out, maxBytes, onBytes)
        }
        if (head.code !in 200..299) throw java.io.IOException("HTTP ${head.code}")
        val cd = head.headers["content-disposition"]
        val name = cd?.let { Regex("(?i)filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?").find(it)?.groupValues?.get(1) }?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        return WebDownloader.Result(head.url, target.length(), head.headers["content-type"], name)
    }
}

/**
 * 老对话 / 模型仍写旧工具名时，换成 3.7.1 的工具和参数（list_dir → list、search_local → list(contains)、
 * kb_search → list(path=config/knowledge, contains)、delete_file → tidy(delete)…）。纯函数。
 */
object LegacyCalls {
    val NAMES = setOf("list_dir", "read_file", "write_file", "edit_file", "search_local", "search_files", "kb_search",
        "web_search", "web_fetch", "delete_file", "move_file", "download", "find_files", "grep")

    fun translate(name: String, args: JsonObject): Pair<String, JsonObject>? {
        fun with(vararg kv: Pair<String, String?>): JsonObject = JsonObject(args + kv.filter { it.second != null }.associate { it.first to JsonPrimitive(it.second!!) })
        val q = Args.str(args, "query", "q", "text", "keywords", "pattern")
        return when (name) {
            "list_dir" -> ListTool.name to args
            "read_file" -> ReadTool.name to args
            "write_file" -> WriteTool.name to args
            "edit_file" -> EditTool.name to args
            "search_local", "grep" -> ListTool.name to JsonObject(args.filterKeys { it !in setOf("query", "q", "keywords") } + listOfNotNull(q?.let { (if (AgentPaths.isGlob(it)) "name" else "contains") to JsonPrimitive(it) }))
            "find_files" -> ListTool.name to JsonObject(args.filterKeys { it !in setOf("query", "q", "pattern") } + listOfNotNull(q?.let { "name" to JsonPrimitive(it) }))
            "search_files" -> {
                val mode = Args.str(args, "mode", "in")?.lowercase()
                val key = if (mode == "name" || (q != null && AgentPaths.isGlob(q))) "name" else "contains"
                ListTool.name to JsonObject(args.filterKeys { it !in setOf("query", "q", "pattern", "mode", "in") } + listOfNotNull(q?.let { key to JsonPrimitive(it) }))
            }
            "kb_search" -> ListTool.name to JsonObject(mapOf("path" to JsonPrimitive("config/knowledge")) + listOfNotNull(q?.let { "contains" to JsonPrimitive(it) }))
            "web_search", "web_fetch" -> WebTool.name to args
            "download" -> WebTool.name to with("save" to (Args.str(args, "save", "path", "to", "dest", "destination") ?: "downloads/"))
            "delete_file" -> TidyTool.name to with("action" to "delete")
            "move_file" -> TidyTool.name to with("action" to "move", "path" to Args.str(args, "path", "from", "src", "source"))
            else -> null
        }
    }
}

/** 3.7.1 工具层的小文案 / 格式（纯函数）。 */
object AgentText371 {
    fun size(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0)
        else -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
    }
}
