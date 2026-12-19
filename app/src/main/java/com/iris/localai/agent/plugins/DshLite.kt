package com.iris.localai.agent.plugins

import android.content.Context
import com.iris.localai.agent.tools.SkillCatalog
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/** 3.7.35：DSH 官方市场里的一个插件条目。 */
data class DshMarketItem(
    val name: String,
    val title: String,
    val description: String,
    val version: String,
    val author: String = "",
    val category: String = "",
    val keywords: String = "",
    val homepage: String = "",
    val sourceType: String = "npm",
    val downloadUrls: List<String> = emptyList(),
    val stars: Int = 0,
    val downloads: Int = 0,
) {
    fun matches(q: String): Boolean {
        val query = q.trim().lowercase()
        if (query.isEmpty()) return true
        return name.lowercase().contains(query) || title.lowercase().contains(query) ||
            description.lowercase().contains(query) || author.lowercase().contains(query) ||
            keywords.lowercase().contains(query) || category.lowercase().contains(query)
    }
}

data class DshMarketResult(
    val items: List<DshMarketItem>,
    val fromCache: Boolean,
    val note: String? = null,
)

/** 一个 DSH 插件包被「轻量兼容」解析后的结果。 */
data class DshMigration(
    val manifest: PluginManifest,
    val extraFiles: Map<String, ByteArray>,
    val skills: Int,
    val mcp: Int,
    val skippedMcp: Int,
    val hasJs: Boolean,
    val unsupported: Boolean,
    val note: String,
)

/**
 * DSH 插件「轻量兼容」：
 *  - 读取 DSH 官方插件市场索引（dl.chimneys.ai / go.chimneys.ai，带 6 小时磁盘缓存）；
 *  - 下载或导入 DSH 的 `.tgz` npm 包，把里面的 SKILL.md 技能/提示词包与 MCP 配置迁移成 IRIDIS 插件；
 *  - 带 JS 逻辑的 DSH 插件不执行代码，manifest 里标记 dshCompat = partial / unsupported，界面明确提示。
 */
object DshLite {
    private const val MAX_DOWNLOAD = 36 * 1024 * 1024
    private const val MAX_UNPACK = 96 * 1024 * 1024
    private const val MAX_ENTRIES = 2500
    private const val MAX_SKILL_FILE = 400_000
    private const val MARKET_TTL = 6 * 3600_000L
    // 3.7.43：搬来 dsh.so（DSH Go 用的同一个插件商店源）的插件市场，
    // 精选榜 1200 条秒开，完整索引（约 1.6 万条）作为兜底；旧的 chimneys 市场也保留兜底。
    private val MARKET_URLS = listOf(
        // 先拉 1200 条精选（944KB，秒开）；完整索引 12MB 只在精选失败时兜底，避免低内存机型 OOM。
        "https://cdn.dsh.so/market/top-rank.json",
        "https://cdn.dsh.so/market/index.json",
        "https://dl.chimneys.ai/market/index.json",
        "https://go.chimneys.ai/market/index.json",
    )

    /** 市场索引里没有、但用户点名要的插件（直接从 npm 装）。 */
    private val FEATURED = listOf(
        DshMarketItem(
            name = "time-sense",
            title = "time-sense（时间感）",
            description = "给智能体装上「时间感」：注入当前时间戳、避免把旧时间当成现在，并教它计算时长/估算耗时。装好后在插件页启用即可。",
            version = "1.0.0",
            author = "philipp-riedele",
            category = "ai",
            keywords = "time 时间 时间感 clock 时钟 时间戳",
            homepage = "https://github.com/philipp-riedele/time-sense",
            sourceType = "npm",
            downloadUrls = listOf(
                "https://registry.npmmirror.com/time-sense/-/time-sense-1.0.0.tgz",
                "https://registry.npmjs.org/time-sense/-/time-sense-1.0.0.tgz",
            ),
            stars = 0,
        ),
    )

    private fun withFeatured(items: List<DshMarketItem>): List<DshMarketItem> {
        val names = items.mapTo(HashSet()) { it.name.lowercase() }
        val extra = FEATURED.filter { it.name.lowercase() !in names && it.name.lowercase() !in setOf("time-sense") }
        // npm 包能直接装，git 来源的轻量兼容装不了：把能装的排在前面（稳定排序，组内仍是星级顺序）。
        return (extra + items).sortedBy { if (it.sourceType.equals("npm", true)) 0 else 1 }
    }
    private val NPM_REGISTRIES = listOf("https://registry.npmmirror.com/", "https://registry.npmjs.org/")

    // ------------------------------------------------------------ 市场索引

    private fun loc(v: Any?): String = when (v) {
        is JSONObject -> v.optString("zh").ifBlank { v.optString("zh-CN") }.ifBlank { v.optString("en") }
        is String -> if (v == "null") "" else v
        else -> ""
    }

    private fun npmTarballUrl(registry: String, name: String, version: String): String {
        val base = registry.trimEnd('/') + "/"
        val baseName = name.substringAfterLast('/')
        return "$base$name/-/$baseName-$version.tgz"
    }

    fun parseMarket(text: String): List<DshMarketItem> {
        val root = JSONObject(text)
        val arr = root.optJSONArray("plugins") ?: return emptyList()
        val out = ArrayList<DshMarketItem>(arr.length())
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val name = p.optString("name").trim()
            if (name.isEmpty()) continue
            val versions = p.optJSONArray("versions")
            val latest = versions?.optJSONObject(0) ?: continue
            val ver = latest.optString("version").trim()
            if (ver.isEmpty()) continue
            val src = latest.optJSONObject("source")
            val type = src?.optString("type")?.ifBlank { "npm" } ?: "npm"
            val urls = ArrayList<String>()
            if (type.equals("npm", true)) {
                val regs = LinkedHashSet<String>()
                src?.optString("registry")?.takeIf { it.startsWith("http") }?.let { regs += it }
                regs += NPM_REGISTRIES
                for (r in regs) urls += npmTarballUrl(r, name, ver)
            } else if (type.equals("git", true)) {
                // Git 来源的 DSH 插件不提供 npm tgz，轻量兼容暂不下载（界面会标不支持）。
                src?.optString("url")?.takeIf { it.isNotBlank() }?.let { urls += it }
            }
            val meta = p.optJSONObject("metadata")
            val kw = ArrayList<String>()
            meta?.optJSONArray("keywords")?.let { a -> for (j in 0 until a.length()) a.optString(j).takeIf { it.isNotBlank() }?.let { kw += it } }
            val category = meta?.optString("category").orEmpty()
            if (category.isNotBlank()) kw += category
            val sort = meta?.optJSONObject("sortKeys")
            val author = when (val a = p.opt("author")) {
                is JSONObject -> a.optString("name").ifBlank { loc(a) }
                is String -> a
                else -> ""
            }
            out += DshMarketItem(
                name = name,
                title = loc(p.opt("title")).ifBlank { name },
                description = loc(p.opt("description")),
                version = ver,
                author = author,
                category = category,
                keywords = kw.joinToString(" "),
                homepage = p.optString("homepage").takeIf { it != "null" }.orEmpty(),
                sourceType = type.lowercase(),
                downloadUrls = urls,
                stars = sort?.optInt("stars", 0) ?: 0,
                downloads = sort?.optInt("npm_weekly_downloads", 0) ?: 0,
            )
        }
        return out.sortedWith(compareByDescending<DshMarketItem> { it.stars }.thenByDescending { it.downloads }.thenBy { it.title.lowercase() })
    }

    suspend fun loadMarket(context: Context, force: Boolean): DshMarketResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val app = context.applicationContext ?: context
        // 3.7.43：换缓存文件名，避免升级后继续读旧的 143 条 chimneys 缓存。
        val cache = File(app.filesDir, "dsh-lite-market-v3743.json")
        val now = System.currentTimeMillis()
        if (!force && cache.isFile && now - cache.lastModified() < MARKET_TTL) {
            val cached = runCatching { parseMarket(cache.readText()) }.getOrNull()
            if (!cached.isNullOrEmpty() && cached.size >= 500) return@withContext DshMarketResult(withFeatured(cached), fromCache = true, note = "使用本地缓存的 DSH 插件目录（6 小时内有效）")
        }
        var lastError: String? = null
        for (u in MARKET_URLS) {
            val text = runCatching { httpGetText(u, 32 * 1024 * 1024) }.getOrElse { e ->
                lastError = e.message ?: e.javaClass.simpleName
                null
            }
            if (!text.isNullOrBlank()) {
                val parsed = runCatching { parseMarket(text) }.getOrElse { e ->
                    lastError = "市场索引解析失败：${e.message}"
                    null
                }
                if (!parsed.isNullOrEmpty()) {
                    runCatching { cache.writeText(text) }
                    return@withContext DshMarketResult(withFeatured(parsed), fromCache = false)
                }
            }
        }
        if (cache.isFile) {
            val cached = runCatching { parseMarket(cache.readText()) }.getOrNull()
            if (!cached.isNullOrEmpty()) return@withContext DshMarketResult(withFeatured(cached), fromCache = true, note = "在线更新失败，显示本地缓存：${lastError ?: "网络不可用"}")
        }
        throw IOException("DSH 插件市场获取失败：${lastError ?: "请检查网络"}")
    }

    /** 下载 DSH 插件 .tgz（npmmirror 优先，npmjs 兜底）。阻塞，IO 线程调用。 */
    fun downloadTgz(item: DshMarketItem): ByteArray {
        if (!item.sourceType.equals("npm", true)) error("该插件来源是 ${item.sourceType}，轻量兼容暂只支持 npm 插件包（.tgz）")
        val urls = item.downloadUrls.ifEmpty {
            NPM_REGISTRIES.map { npmTarballUrl(it, item.name, item.version) }
        }
        var last: Throwable? = null
        for (u in urls) {
            try {
                val bytes = httpGetBytes(u, MAX_DOWNLOAD)
                if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) return bytes
                // npm 直链偶尔 404 返回 HTML，继续尝试下一个源
                last = IOException("下载内容不是 .tgz 压缩包")
            } catch (e: Throwable) {
                last = e
            }
        }
        // 最后尝试从注册表元数据里拿 dist.tarball
        for (reg in NPM_REGISTRIES) {
            try {
                val meta = JSONObject(httpGetText(reg.trimEnd('/') + "/" + item.name + "/" + item.version, 4 * 1024 * 1024))
                val tar = meta.optJSONObject("dist")?.optString("tarball").orEmpty()
                if (tar.startsWith("http")) {
                    val bytes = httpGetBytes(tar, MAX_DOWNLOAD)
                    if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) return bytes
                }
            } catch (e: Throwable) {
                last = e
            }
        }
        throw IOException("DSH 插件下载失败：${last?.message ?: "网络不可用"}")
    }

    private fun httpGetBytes(url: String, max: Int): ByteArray {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 90_000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("User-Agent", "IRIDIS-DshLite/1.0")
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val len = c.contentLengthLong
            if (len > max) throw IOException("文件太大（${len / 1024 / 1024}MB，上限 ${max / 1024 / 1024}MB）")
            c.inputStream.use { ins ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > max) throw IOException("文件超过上限 ${max / 1024 / 1024}MB")
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            c.disconnect()
        }
    }

    private fun httpGetText(url: String, max: Int): String = String(httpGetBytes(url, max), Charsets.UTF_8).removePrefix("\uFEFF")

    // ------------------------------------------------------------ tgz 解析

    private fun readFully(ins: java.io.InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) return off > 0
            off += n
        }
        return true
    }

    private fun cString(b: ByteArray, off: Int, len: Int): String {
        var end = off
        val limit = minOf(off + len, b.size)
        while (end < limit && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    private fun parseTarSize(h: ByteArray): Long {
        val raw = cString(h, 124, 12).trim()
        if (raw.isEmpty()) return 0
        return raw.toLongOrNull(8) ?: 0
    }

    private fun parsePaxPath(data: ByteArray): String? {
        val s = String(data, Charsets.UTF_8)
        for (line in s.split('\n')) {
            val sp = line.indexOf(' ')
            if (sp <= 0) continue
            val rec = line.substring(sp + 1)
            if (rec.startsWith("path=")) return rec.removePrefix("path=")
        }
        return null
    }

    /** 解压 gzip 的 tar 包，返回归一化后的文件表（去掉 npm 的 package/ 顶层目录）。 */
    fun unzipTgz(bytes: ByteArray): Map<String, ByteArray> {
        if (bytes.isEmpty()) error("插件包是空的")
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var count = 0
        GZIPInputStream(ByteArrayInputStream(bytes)).use { gz ->
            val header = ByteArray(512)
            var pendingName: String? = null
            while (true) {
                if (!readFully(gz, header)) break
                if (header.all { it == 0.toByte() }) break
                val type = header[156].toInt().toChar()
                val size = parseTarSize(header)
                if (size < 0 || size > MAX_UNPACK) error("压缩包内文件大小异常")
                val rawName = cString(header, 0, 100)
                val prefix = cString(header, 345, 155)
                val name = pendingName ?: if (prefix.isNotBlank()) "$prefix/$rawName" else rawName
                pendingName = null
                val padded = ((size + 511) / 512) * 512
                if (type == 'L' || type == 'x' || type == 'g') {
                    val data = ByteArray(size.toInt())
                    if (data.isNotEmpty() && !readFully(gz, data)) break
                    var skip = (padded - size).toInt()
                    val tmp = ByteArray(512)
                    while (skip > 0) {
                        val n = gz.read(tmp, 0, minOf(skip, tmp.size))
                        if (n < 0) break
                        skip -= n
                    }
                    if (type == 'L') pendingName = String(data, Charsets.UTF_8).trimEnd('\u0000')
                    else if (type == 'x') pendingName = parsePaxPath(data)
                    continue
                }
                if (type == '5') {
                    // 目录项：跳过数据（正常为 0）
                    var skip = padded.toInt()
                    val tmp = ByteArray(512)
                    while (skip > 0) {
                        val n = gz.read(tmp, 0, minOf(skip, tmp.size))
                        if (n < 0) break
                        skip -= n
                    }
                    continue
                }
                if (size > Int.MAX_VALUE) error("压缩包内文件过大")
                val data = ByteArray(size.toInt())
                if (data.isNotEmpty() && !readFully(gz, data)) break
                var skip = (padded - size).toInt()
                val tmp = ByteArray(512)
                while (skip > 0) {
                    val n = gz.read(tmp, 0, minOf(skip, tmp.size))
                    if (n < 0) break
                    skip -= n
                }
                if (++count > MAX_ENTRIES) error("压缩包文件太多（上限 $MAX_ENTRIES 个）")
                total += data.size
                if (total > MAX_UNPACK) error("压缩包解压后太大（上限 ${MAX_UNPACK / 1024 / 1024}MB）")
                var n = name.replace('\\', '/').trimStart('/')
                while (n.startsWith("./")) n = n.removePrefix("./")
                if (n.isEmpty() || n.contains("..")) continue
                out[n] = data
            }
        }
        // npm 包统一包在 package/ 目录下：去掉统一的第一层目录
        if (out.isNotEmpty()) {
            val firsts = out.keys.map { it.substringBefore('/') }.distinct()
            if (firsts.size == 1) {
                val pre = firsts[0] + "/"
                if (out.keys.all { it.contains('/') }) {
                    val stripped = LinkedHashMap<String, ByteArray>()
                    for ((k, v) in out) stripped[k.removePrefix(pre)] = v
                    return stripped
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------ 包解析与迁移

    private fun slug(raw: String, fallback: String = "dsh-plugin"): String {
        val s = PluginManager.slugify(raw).trim('-')
        val ok = s.take(38).ifBlank { fallback }.trim('-')
        return ok.ifBlank { fallback }.let { if (it.first().isLetterOrDigit()) it else "dsh-$it" }
    }

    private fun textOf(bytes: ByteArray): String = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")

    private fun resolveLocalized(v: Any?): String = when (v) {
        is JSONObject -> v.optString("zh").ifBlank { v.optString("zh-CN") }.ifBlank { v.optString("en") }
        is String -> v
        else -> ""
    }

    private fun isCodeFile(path: String): Boolean {
        val n = path.lowercase()
        return n.endsWith(".js") || n.endsWith(".mjs") || n.endsWith(".cjs") || n.endsWith(".ts") || n.endsWith(".tsx") || n.endsWith(".jsx")
    }

    /**
     * 解析一个 DSH 插件 `.tgz` 包，生成可交给 PluginManager.install 的清单与技能文件。
     * 纯函数（不碰磁盘），方便测试。
     */
    fun readTgz(bytes: ByteArray, marketTitle: String = "", marketDesc: String = "", marketAuthor: String = ""): DshMigration {
        val files = unzipTgz(bytes)
        require(files.isNotEmpty()) { "压缩包是空的" }
        val pkgBytes = files["package.json"] ?: files.entries.firstOrNull { it.key.endsWith("/package.json") && !it.key.contains("node_modules") }?.value
        require(pkgBytes != null) { "DSH 插件包里没有 package.json" }
        val pkg = JSONObject(textOf(pkgBytes))
        val pkgName = pkg.optString("name").trim().ifEmpty { "dsh-plugin-" + System.currentTimeMillis().toString(36) }
        val version = pkg.optString("version").trim().ifEmpty { "1.0.0" }
        val desc = marketDesc.ifBlank { pkg.optString("description").trim() }
        val dshGo = pkg.optJSONObject("dshGo")
        val title = marketTitle.ifBlank { resolveLocalized(dshGo?.opt("title")) }.ifBlank { pkgName }
        val author = marketAuthor.ifBlank {
            when (val a = pkg.opt("author")) {
                is JSONObject -> a.optString("name")
                is String -> a
                else -> ""
            }
        }
        val homepage = pkg.optString("homepage").takeIf { it != "null" }?.trim().orEmpty()

        // 1) 找 SKILL.md（可能在 skills/<name>/、skill/、assets/skills/<name>/，甚至包根目录）
        val skillMdKeys = files.keys.filter { !it.contains("node_modules/") && it.substringAfterLast('/').equals("SKILL.md", ignoreCase = true) }
            .sortedBy { it.count { c -> c == '/' } }
        data class SkillPack(val root: String, val slug: String, val name: String, val desc: String)
        val skills = ArrayList<SkillPack>()
        val usedSlugs = HashSet<String>()
        val skillRoots = ArrayList<String>()
        for (mdKey in skillMdKeys) {
            val root = mdKey.substringBeforeLast('/', "")
            val mdBytes = files[mdKey] ?: continue
            val text = textOf(mdBytes)
            val (meta, _) = runCatching { SkillCatalog.frontMatter(text) }.getOrDefault(emptyMap<String, String>() to text)
            val fmName = meta["name"].orEmpty().trim()
            val fmDesc = meta["description"].orEmpty().trim()
            val folder = root.substringAfterLast('/')
            var slug = PluginManager.slugify(fmName).ifBlank {
                if (folder.isNotBlank() && !folder.equals("skill", true) && !folder.equals("skills", true)) PluginManager.slugify(folder) else ""
            }.ifBlank { PluginManager.slugify(pkgName) }.ifBlank { "skill" }.take(38).trim('-')
            if (slug.isBlank()) slug = "skill"
            var unique = slug
            var n = 2
            while (!usedSlugs.add(unique)) { unique = "$slug-$n"; n++ }
            skills += SkillPack(if (root.isEmpty()) "" else "$root/", unique, fmName.ifBlank { unique }, fmDesc)
            if (root.isNotEmpty()) skillRoots += "$root/"
        }

        // 2) 复制技能文件到 skills/<slug>/...
        val extra = LinkedHashMap<String, ByteArray>()
        val manifestSkills = ArrayList<PluginSkill>()
        var copiedFiles = 0
        for (sk in skills) {
            manifestSkills += PluginSkill(sk.slug, sk.desc, "")
            for ((path, data) in files) {
                if (sk.root.isEmpty()) {
                    // 技能在包根目录：只拿 SKILL.md 和文档/参考目录，不把整个 JS 工程塞进技能
                    if (!path.equals("SKILL.md", true)) {
                        if (isCodeFile(path) || path == "package.json" || path == "cordis.patch.yml") continue
                        if (!path.contains('/')) continue
                        if (path.startsWith("lib/") || path.startsWith("src/") || path.startsWith("scripts/")) continue
                    }
                } else if (!path.startsWith(sk.root)) continue
                if (path.contains("node_modules/")) continue
                if (data.size > MAX_SKILL_FILE) continue
                val rel = if (sk.root.isEmpty()) path else path.removePrefix(sk.root)
                if (rel.isBlank() || rel.contains("..")) continue
                val target = "skills/${sk.slug}/$rel"
                if (extra.size >= 80) break
                extra[target] = data
                copiedFiles++
            }
        }

        // 3) 从 package.json 或 mcp*.json 里找 MCP 服务器配置
        val mcpSeen = HashSet<String>()
        val mcpList = ArrayList<PluginMcp>()
        var skippedMcp = 0
        fun addMcp(name: String, o: JSONObject) {
            val url = o.optString("url").trim()
            if (url.isBlank()) {
                if (o.optString("command").isNotBlank()) skippedMcp++
                return
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) { skippedMcp++; return }
            val nm = name.trim().ifBlank { "mcp" + (mcpList.size + 1) }
            val key = nm.lowercase() + "|" + url
            if (!mcpSeen.add(key)) return
            val headers = ArrayList<Pair<String, String>>()
            o.optJSONObject("headers")?.let { h ->
                for (k in h.keys()) {
                    val v = h.optString(k)
                    if (v.isNotBlank()) headers += k to v
                }
            }
            val token = o.optString("token").trim()
            if (token.isNotBlank() && headers.none { it.first.equals("Authorization", true) }) headers += "Authorization" to "Bearer $token"
            if (mcpList.size >= 8) { skippedMcp++; return }
            mcpList += PluginMcp(name = nm, url = url, token = token, headers = headers.toMap())
        }
        fun scanMcpContainer(o: JSONObject) {
            val keys = listOf("mcpServers", "mcp_servers", "servers")
            var found = false
            for (k in keys) {
                val obj = o.optJSONObject(k) ?: continue
                found = true
                for (name in obj.keys()) {
                    (obj.opt(name) as? JSONObject)?.let { addMcp(name, it) }
                }
            }
            if (!found && (o.has("url") || o.has("command"))) addMcp(o.optString("name", "mcp"), o)
        }
        for (k in listOf("mcpServers", "mcp_servers", "mcp")) {
            (pkg.opt(k) as? JSONObject)?.let { scanMcpContainer(it) }
            (pkg.opt(k) as? JSONArray)?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    addMcp(o.optString("name", "mcp${i + 1}"), o)
                }
            }
        }
        pkg.optJSONObject("dsh")?.optJSONObject("mcp")?.let { scanMcpContainer(it) }
        for ((path, data) in files) {
            if (data.size > 1_000_000) continue
            val base = path.substringAfterLast('/').lowercase()
            if (base != "mcp.json" && base != ".mcp.json" && base != "mcpservers.json" && base != "mcp_servers.json" && base != "mcp-config.json") continue
            if (path.contains("node_modules/")) continue
            val obj = runCatching { JSONObject(textOf(data)) }.getOrNull() ?: continue
            scanMcpContainer(obj)
        }

        // 4) 判断是否带 JS 插件逻辑（技能目录里的参考脚本不算插件运行逻辑）
        val codeOutsideSkills = files.keys.any { path ->
            if (path.contains("node_modules/")) return@any false
            val inSkill = skillRoots.any { path.startsWith(it) }
            !inSkill && (isCodeFile(path) || path.startsWith("lib/") || path.startsWith("src/") || path.startsWith("dist/"))
        }
        val hasJsManifest = pkg.has("main") || pkg.has("exports") || pkg.optJSONObject("dsh")?.has("bundle") == true ||
            pkg.optJSONObject("dsh")?.has("client") == true || dshGo != null
        val hasJs = hasJsManifest || codeOutsideSkills || files.keys.any { isCodeFile(it) && !skillRoots.any { r -> r.isNotEmpty() && it.startsWith(r) } }

        val migrated = skills.size + mcpList.size
        val compat: String
        val note: String
        if (hasJs) {
            if (migrated > 0) {
                compat = "partial"
                note = "DSH 部分兼容：插件 JS 逻辑不支持（IRIDIS 不执行 DSH 插件代码）；已迁移技能 ${skills.size} 个、MCP ${mcpList.size} 个" +
                    (if (skippedMcp > 0) "；另有 $skippedMcp 个本地命令 MCP 不支持" else "") + "。"
            } else {
                compat = "unsupported"
                note = "不支持的 DSH JS 插件：轻量兼容不执行插件 JS 逻辑，且包内未发现可迁移的 SKILL.md 技能或远程 MCP 配置" +
                    (if (skippedMcp > 0) "（有 $skippedMcp 个本地命令 MCP 也不支持）" else "") + "。DSH 引擎已移除，无法运行 JS 插件。"
            }
        } else if (migrated > 0) {
            compat = "compatible"
            note = "已迁移技能 ${skills.size} 个、MCP ${mcpList.size} 个" + (if (copiedFiles > 0) "（含 $copiedFiles 个技能文件）" else "") + "。"
        } else {
            compat = "unsupported"
            note = "没有发现可迁移的 SKILL.md 技能或 MCP 配置，未导入任何内容。"
        }

        val idBase = ("dsh-" + PluginManager.slugify(pkgName)).trim('-')
        val id = if (idBase.length in 2..41 && Regex("[a-z0-9][a-z0-9._-]{1,40}").matches(idBase)) idBase
        else ("dsh-" + Integer.toHexString((pkgName + version).hashCode())).take(20)
        val manifest = PluginManifest(
            id = id,
            name = title.take(60),
            version = version,
            description = desc.take(600),
            author = author.take(80),
            homepage = homepage,
            skills = manifestSkills,
            mcp = mcpList,
            dshCompat = compat,
            dshNote = note,
            dshPackage = pkgName,
            dshVersion = version,
            dshJs = hasJs,
        )
        return DshMigration(manifest, extra, skills.size, mcpList.size, skippedMcp, hasJs, compat == "unsupported", note)
    }

    /** 解析 `.tgz` 并转成可序列化 JSON 的调试摘要（用于日志/自测）。 */
    fun describe(m: DshMigration): String =
        "${m.manifest.dshPackage}@${m.manifest.version} compat=${m.manifest.dshCompat} skills=${m.skills} mcp=${m.mcp} js=${m.hasJs}"
}