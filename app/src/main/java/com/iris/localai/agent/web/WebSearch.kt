package com.iris.localai.agent.web

import com.iris.localai.agent.tools.WebFetchTool
import com.iris.localai.agent.core.*
import com.iris.localai.agent.tools.*
import com.iris.localai.agent.workspace.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder

/**
 * which search service web_search uses (设置 › 智能体 › 联网搜索). 2.0.0: GOOGLE_BROWSER
 * (the default) and BING_BROWSER search in the in-app browser like on the phone; [short] is the
 * picker's label.
 */
enum class SearchProvider(val label: String, val short: String) {
    GOOGLE_BROWSER("谷歌（浏览器）：像在手机上搜索，验证失败时改用必应", "谷歌"),
    BING_BROWSER("必应（浏览器）：内置浏览器打开必应，国内直连", "必应"),
    // 3.7.50: 国外搜索站——已从大陆网络实测可直连、无需梯子；在内置浏览器里打开（共用 Cookie，验证码手动过一次即可）。
    SWISSCOWS("Swisscows（瑞士，国外）：必应/Brave 结果的隐私搜索引擎，国内可直连", "Swisscows"),
    YANDEX("Yandex（俄罗斯，国外）：综合搜索引擎，国内可直连（遇验证码在浏览器页点一次）", "Yandex"),
    MOJEEK("Mojeek（英国，国外）：独立索引搜索引擎，英文内容，国内可直连", "Mojeek"),
    SEZNAM("Seznam（捷克，国外）：综合搜索引擎，国内可直连", "Seznam"),
    MARGINALIA("Marginalia（国外独立索引）：英文技术/个人站，国内可直连", "Marginalia"),
    AUTO("自动（必应，失败时 DuckDuckGo）", "自动"),
    BING("必应", "必应"),
    DUCKDUCKGO("DuckDuckGo", "DuckDuckGo"),
    SEARXNG("自建 SearXNG", "自建 SearXNG");

    companion object {
        // 3.7.44：普通搜索改回内置浏览器（必应/谷歌页面），验证失败或读不到结果时自动退回必应 HTTP。
        // 默认必应（国内直连），谷歌保留给能直连的网络环境。
        val DEFAULT = BING_BROWSER
        /** 3.7.50: 国外可直连的搜索引擎（按推荐顺序）。 */
        val FOREIGN = listOf(SWISSCOWS, YANDEX, MOJEEK, SEZNAM, MARGINALIA)
        val LISTED = listOf(BING_BROWSER, GOOGLE_BROWSER) + FOREIGN + SEARXNG
        /** AUTO/BING/DUCKDUCKGO 这类旧设置统一显示为「必应（浏览器）」。 */
        fun shownAs(p: SearchProvider): SearchProvider = if (p in LISTED) p else BING_BROWSER
        fun parse(s: String?): SearchProvider = entries.firstOrNull { it.name.equals(s?.trim(), true) } ?: DEFAULT
    }
}

/** one search hit. */
data class SearchHit(val title: String, val url: String, val snippet: String, val source: String = "", val date: String = "")

/**
 * 1.11.1 `web_search`: the agent's way online for news, weather, prices and anything recent.
 * Reads Bing's RSS results (web, or news when the query asks for news), falling back to the
 * HTML result page. Read-only (only the query leaves the phone), on and allowed by default, so a
 * small model asked "找一下新闻" no longer answers that it has no internet.
 */
object WebSearchTool : AgentTool {
    override val group = ToolGroup.WEB
    override val name = "web_search"
    override val label = "网页搜索"
    override val description = "搜索网页或新闻，返回前几条结果的标题、摘要和链接；有链接就用 web_fetch（或 url 参数）直接读该页"
    override val promptLine = "web_search(query, news?: bool) | for the internet (news, facts, prices, people, anything outside the user's files) — always use this instead of search_local for web queries | have a link? web_fetch(url) / web_search(url): read that page, don't search it"
    override val risk = ToolRisk.NETWORK
    override val defaultPermission: Permission = Permission.ALLOW

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        // one web tool — a url reads that page (the former web_fetch).
        if (Args.str(args, "url", "link", "href") != null && Args.str(args, "query", "q") == null) return WebFetchTool.run(args, env)
        val q = query(args)?.trim()
            ?: throw IllegalArgumentException("缺少参数 query")
        if (q.isEmpty()) throw IllegalArgumentException("缺少参数 query")
        // 小模型常把整条链接当搜索词：直接读该页
        SearchText.asUrl(q)?.let { u -> return WebFetchTool.run(JsonObject(mapOf("url" to JsonPrimitive(u))), env) }
        val fresh = SearchText.looksFresh(q)
        val effectiveQ = SearchText.freshQuery(q)
        val news = Args.bool(args, "news") ?: (SearchText.looksLikeNews(q) || fresh)
        // 谷歌/必应（浏览器） search in the shared in-app browser; a captcha (or no readable
        // results) falls back to Bing over HTTP for this query, with the reason in the output.
        var notice: String? = null
        var blocked: String? = null
        // news goes to Bing's news feed first (dated articles, not portal home pages).
        if (news && env.fetcher != null) {
            val nh = runCatching { SearchText.newsFeed(env.fetcher, effectiveQ) }.getOrDefault(emptyList())
            if (nh.isNotEmpty()) return ok(effectiveQ, "必应新闻", nh, null, env)
        }
        // 3.7.44：搜索重新走内置浏览器（页面结果更全）；验证失败/无结果时退回 HTTP 必应。
        if (BrowserSearch.isBrowser(env.searchProvider) && env.searchBrowser != null) {
            val o = BrowserSearch.search(env.searchBrowser, env.searchProvider, effectiveQ, news)
            if (o.hits.isNotEmpty()) return ok(effectiveQ, o.engine, o.hits, null, env)
            notice = o.notice ?: "Note: ${o.engine} gave no readable results"
            blocked = when (o.block) {
                BrowserSearch.Block.CAPTCHA -> "需人机验证"
                BrowserSearch.Block.CONSENT -> "需手动同意"
                null -> "无结果"
            }.let { o.engine.substringBefore('（') + it }
        }
        val fetcher = env.fetcher ?: return ToolResult(false, "Error: network is not available" + (notice?.let { " ($it)" } ?: ""), blocked ?: "不可用")
        val http = if (BrowserSearch.isBrowser(env.searchProvider)) SearchProvider.AUTO else env.searchProvider
        val (engine, hits) = SearchText.search(fetcher, effectiveQ, news, http, env.searxUrl)
        if (hits.isEmpty()) return ToolResult(false, "Error: no results for \"$effectiveQ\" (try other keywords)" + (notice?.let { "\n$it" } ?: ""), blocked ?: "没有结果")
        return ok(effectiveQ, engine, hits, notice?.let { if (isZh(it)) "$it（本次改用$engine）" else "$it; used $engine instead." }, env, blocked)
    }

    private fun isZh(s: String) = s.any { it.code > 0x2E80 }

    private val QUERY_KEYS = arrayOf("query", "q", "keywords", "keyword", "text", "search")

    /** the query; a list of words (`"query": ["三体", "小说"]`) is joined with spaces. */
    internal fun query(args: JsonObject): String? = QUERY_KEYS.firstNotNullOfOrNull { k ->
        when (val v = args[k]) {
            is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content?.trim() }
                .filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }
            is JsonPrimitive -> v.takeIf { it !is JsonNull }?.content
            else -> null
        }
    }

    private fun ok(q: String, engine: String, hits: List<SearchHit>, notice: String?, env: ToolEnv, blocked: String? = null): ToolResult {
        val text = (notice?.let { "$it\n" } ?: "") + SearchText.render(q, hits)
        val summary = "$engine · ${hits.size} 条结果" + (blocked?.let { " · $it" } ?: "")
        return ToolResult(true, com.iris.localai.agent.tools.capTokens(text, env.outputTokens), summary)
    }
}

/** Pure helpers of web_search (unit-tested on saved pages). */
object SearchText {
    const val MAX_HITS = 5
    const val SNIPPET_CHARS = 160
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"

    private val NEWS = Regex("(?i)新闻|新聞|头条|頭條|热点|熱點|最新消息|今日要闻|\\bnews\\b|headlines?")
    private val FRESH = Regex("(?i)最新|最近|近期|今年|目前|现在|現時|当下|发布|發佈|上市|新款|新版|新版本|更新|动态|動態|进展|進展|latest|newest|recent|current|just released|release notes?|update")

    fun looksLikeNews(q: String): Boolean = NEWS.containsMatchIn(q)

    /** 问「最新/现在/发布」这类时效性问题：结果可能很旧，需要把当前年月带进搜索词。 */
    fun looksFresh(q: String): Boolean = FRESH.containsMatchIn(q)

    /** 给 MCP 搜索参数里的查询词补当前年月（只改字符串 query/q/keywords…，其它字段原样保留）。 */
    fun enrichSearchArgs(args: JsonObject, now: Long = System.currentTimeMillis()): JsonObject {
        val key = listOf("query", "q", "keywords", "keyword", "text", "search").firstOrNull { k ->
            val v = args[k]
            v is JsonPrimitive && v !is JsonNull && v.isString && v.content.isNotBlank()
        } ?: return args
        val raw = (args[key] as JsonPrimitive).content
        val enriched = freshQuery(raw, now)
        if (enriched == raw) return args
        return JsonObject(args + (key to JsonPrimitive(enriched)))
    }

    /** 时效性搜索自动补当前年月；已有四位年份就不再重复补。 */
    fun freshQuery(q: String, now: Long = System.currentTimeMillis()): String {
        if (!looksFresh(q) && !looksLikeNews(q)) return q
        val t = q.trim()
        if (Regex("(?<!\\d)(?:19|20)\\d{2}(?!\\d)").containsMatchIn(t)) return t
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getDefault(), java.util.Locale.CHINA).apply { timeInMillis = now }
        val y = cal.get(java.util.Calendar.YEAR)
        val m = cal.get(java.util.Calendar.MONTH) + 1
        val suffix = if (t.any { it.code > 0x2E80 }) " ${y}年${m}月" else " ${y}-${m.toString().padStart(2, '0')}"
        return t + suffix
    }

    private val BARE_HOST = Regex("^(?:www\\.)?(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,24}(?::\\d{1,5})?(?:[/?#]\\S*)?$", RegexOption.IGNORE_CASE)

    /** 搜索词（去空白、去包裹的引号/尖括号）本身是 http(s) 链接或「域名/路径」时返回要读的 URL，否则 null。 */
    fun asUrl(q: String): String? {
        val t = q.trim().trim('"', '\'', '<', '>', '`', '“', '”').trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        if (Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(t)) return t
        // 裸域名要带路径（github.com/a/b）或以 www. 开头，免得把「node.js」「v2.6」之类当网址
        if (!BARE_HOST.matches(t)) return null
        if (!(t.contains('/') || t.startsWith("www.", ignoreCase = true))) return null
        return "https://$t"
    }

    fun rssUrl(q: String, news: Boolean): String {
        val e = URLEncoder.encode(q, "UTF-8")
        return if (news) "https://www.bing.com/news/search?q=$e&format=rss" else "https://www.bing.com/search?format=rss&q=$e"
    }

    /** Bing news RSS, newest first; a bare 「新闻」 asks for today's headlines. */
    fun newsFeed(f: WebFetcher, q: String): List<SearchHit> {
        val bare = q.replace(NEWS, "").replace(Regex("[\\s最近期今日今天的一下帮我找看]+"), "").isEmpty()
        val query = if (bare) "今日要闻" else q
        val body = runCatching { f.fetch(rssUrl(query, true), UA) }.getOrNull()?.takeIf { it.status in 200..299 }?.body ?: return emptyList()
        return newestFirst(parseRss(body)).take(MAX_HITS)
    }

    private val RSS_DATE = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.US)
    /** Hits with a date first, newest first; undated keep their order after them. */
    fun newestFirst(hits: List<SearchHit>): List<SearchHit> = hits.withIndex().sortedWith(compareByDescending<IndexedValue<SearchHit>> {
        runCatching { synchronized(RSS_DATE) { RSS_DATE.parse(it.value.date)?.time } }.getOrNull() ?: Long.MIN_VALUE
    }.thenBy { it.index }).map { it.value }

    fun htmlUrl(q: String): String = "https://www.bing.com/search?q=" + URLEncoder.encode(q, "UTF-8")

    /** behaviour: Bing only. */
    fun search(f: WebFetcher, q: String, news: Boolean): List<SearchHit> = search(f, q, news, SearchProvider.AUTO, "").second

    /**
     * searches with [provider]; AUTO tries Bing, then DuckDuckGo. Returns the provider that
     * answered (label) and its hits.
     */
    fun search(f: WebFetcher, q: String, news: Boolean, provider: SearchProvider, searxUrl: String): Pair<String, List<SearchHit>> {
        fun get(u: String): String? = runCatching { f.fetch(u, UA) }.getOrNull()?.takeIf { it.status in 200..299 }?.body
        fun bing(): List<SearchHit> {
            var hits = get(rssUrl(q, news))?.let { parseRss(it) }.orEmpty()
            if (hits.isEmpty() && news) hits = get(rssUrl(q, false))?.let { parseRss(it) }.orEmpty()
            if (hits.isEmpty()) hits = get(htmlUrl(q))?.let { parseHtml(it) }.orEmpty()
            return hits
        }
        fun ddg(): List<SearchHit> = get(ddgUrl(q))?.let { parseDdgLite(it) }.orEmpty()
        fun searx(): List<SearchHit> = searxApi(searxUrl, q)?.let { u -> get(u)?.let { parseSearx(it) } }.orEmpty()
        val order: List<Pair<String, () -> List<SearchHit>>> = when (provider) {
            SearchProvider.BING -> listOf("必应" to ::bing)
            SearchProvider.DUCKDUCKGO -> listOf("DuckDuckGo" to ::ddg)
            SearchProvider.SEARXNG -> listOf("SearXNG" to ::searx, "必应" to ::bing)
            // the browser providers reach here only as the HTTP fallback (no browser / captcha)
            // 3.7.50: 新增的国外引擎只走内置浏览器；这里作为没有浏览器时的兜底，仍用必应。
            SearchProvider.AUTO, SearchProvider.GOOGLE_BROWSER, SearchProvider.BING_BROWSER,
            SearchProvider.SWISSCOWS, SearchProvider.YANDEX, SearchProvider.MOJEEK,
            SearchProvider.SEZNAM, SearchProvider.MARGINALIA -> listOf("必应" to ::bing, "DuckDuckGo" to ::ddg)
        }
        for ((label, run) in order) {
            val hits = runCatching { run() }.getOrDefault(emptyList())
            if (hits.isNotEmpty()) return label to hits.take(MAX_HITS)
        }
        return (order.firstOrNull()?.first ?: "") to emptyList()
    }

    fun ddgUrl(q: String): String = "https://lite.duckduckgo.com/lite/?q=" + URLEncoder.encode(q, "UTF-8")

    /** `https://searx.example` → its JSON API url, or null when not http(s). */
    fun searxApi(base: String, q: String): String? {
        val b = base.trim().trimEnd('/')
        if (!b.startsWith("http://") && !b.startsWith("https://")) return null
        return "$b/search?format=json&q=" + URLEncoder.encode(q, "UTF-8")
    }

    private val DDG_LINK = Regex("(?s)<a[^>]*href=[\"']([^\"']+)[\"'][^>]*class=[\"']result-link[\"'][^>]*>(.*?)</a>|<a[^>]*class=[\"']result-link[\"'][^>]*href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>")
    private val DDG_SNIPPET = Regex("(?s)<td[^>]*class=[\"']result-snippet[\"'][^>]*>(.*?)</td>")

    fun parseDdgLite(html: String): List<SearchHit> {
        val links = DDG_LINK.findAll(html).toList()
        val snippets = DDG_SNIPPET.findAll(html).map { clean(it.groupValues[1]) }.toList()
        return links.mapIndexedNotNull { i, m ->
            val href = decode(m.groupValues[1].ifEmpty { m.groupValues[3] })
            val title = clean(m.groupValues[2].ifEmpty { m.groupValues[4] })
            val url = ddgRealUrl(href)
            // ads (duckduckgo.com/y.js) and links that did not unwrap are not results
            if (title.isEmpty() || !url.startsWith("http") || WebText.isEngineLink(url)) null
            else SearchHit(title, url, WebText.clip(snippets.getOrNull(i).orEmpty(), SNIPPET_CHARS))
        }.distinctBy { it.url }
    }

    /** `//duckduckgo.com/l/?uddg=<encoded>&rut=…` (also relative `/l/?uddg=`) → the real url. 2.5.2: [WebText.unwrapRedirect]. */
    fun ddgRealUrl(href: String): String = WebText.unwrapRedirect(href)

    fun parseSearx(json: String): List<SearchHit> = runCatching {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject
        val arr = root["results"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        arr.mapNotNull { e ->
            val o = e as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            fun str(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            val url = str("url"); val title = clean(str("title"))
            if (url.isEmpty() || title.isEmpty()) null else SearchHit(title, url, WebText.clip(clean(str("content")), SNIPPET_CHARS), str("engine"))
        }.distinctBy { it.url }
    }.getOrDefault(emptyList())

    private val ITEM = Regex("(?s)<item>(.*?)</item>")
    private fun tag(s: String, name: String): String =
        Regex("(?s)<$name>(.*?)</$name>").find(s)?.groupValues?.get(1)?.let { cdata(it) }.orEmpty()
    private fun cdata(s: String) = s.trim().removePrefix("<![CDATA[").removeSuffix("]]>")

    fun parseRss(xml: String): List<SearchHit> = ITEM.findAll(xml).mapNotNull { m ->
        val it = m.groupValues[1]
        val title = clean(tag(it, "title"))
        val url = realUrl(decode(tag(it, "link")))
        if (title.isEmpty() || url.isEmpty() || WebText.isEngineLink(url)) return@mapNotNull null
        SearchHit(title, url, WebText.clip(clean(tag(it, "description")), SNIPPET_CHARS), clean(tag(it, "News:Source")), shortDate(tag(it, "pubDate")))
    }.distinctBy { it.url }.toList()

    private val ALGO = Regex("(?s)<li class=\"b_algo\"(.*?)</li>")
    private val H2A = Regex("(?s)<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>")
    private val PARA = Regex("(?s)<p[^>]*>(.*?)</p>")

    fun parseHtml(html: String): List<SearchHit> = ALGO.findAll(html).mapNotNull { m ->
        val b = m.groupValues[1]
        val a = H2A.find(b) ?: return@mapNotNull null
        val url = realUrl(decode(a.groupValues[1]))
        val title = clean(a.groupValues[2])
        if (title.isEmpty() || !url.startsWith("http") || WebText.isEngineLink(url)) return@mapNotNull null
        SearchHit(title, url, WebText.clip(clean(PARA.find(b)?.groupValues?.get(1).orEmpty()), SNIPPET_CHARS))
    }.distinctBy { it.url }.toList()

    /** Unwraps Bing's click-tracking links (`/ck/a?…&u=a1<base64url>`, `apiclick.aspx?…&url=`). */
    fun realUrl(u: String): String = WebText.unwrapRedirect(u) // one unwrapper (checks the decoded target is http/https)

    private fun decode(s: String) = s.replace("&amp;", "&")

    /** entities are decoded once inside [HtmlText.toText] (a second pass turned "&amp;#39;" into "'"). */
    fun clean(s: String): String = HtmlText.toText(cdata(s)).replace('\n', ' ').replace(Regex("\\s+"), " ").trim()

    /** "Fri, 16 Oct 2026 00:51:55 GMT" → "16 Oct 2026". */
    fun shortDate(s: String): String = Regex("\\d{1,2} \\w{3} \\d{4}").find(s)?.value.orEmpty()

    /** the expanded card without the model-facing instruction and notes. */
    fun forPeople(tool: String, detail: String): String =
        if (tool != "web_search" || !detail.contains("Search results for")) detail
        else detail.substringAfter("Search results for").substringAfter('\n').trimStart('\n')

    fun render(q: String, hits: List<SearchHit>): String = buildString {
        // tells the model to answer from the snippets (it used to read "read a page for
        // details" as the next step and kept fetching until the step limit).
        append("Search results for \"").append(q).append("\" (today is ").append(java.time.LocalDate.now()).append("; answer from these, citing them inline as [1], [2]; web_fetch a url only if more detail is needed):\n")
        if (looksFresh(q)) append("【时效提醒】当前日期 ").append(java.time.LocalDate.now()).append("。只把发布日期在近期（本月/上月）的结果当作「最新」；若结果全是旧页面或没提到最新版本，必须换更具体的关键词（具体版本号、官网 release notes、当前年月）再搜，禁止拿旧结果当最新回答。\n")
        hits.forEachIndexed { i, h ->
            append(i + 1).append(". ").append(h.title)
            val meta = listOf(h.source, h.date).filter { it.isNotBlank() }.joinToString(", ")
            if (meta.isNotEmpty()) append(" (").append(meta).append(')')
            append('\n')
            if (h.snippet.isNotBlank()) append("   ").append(h.snippet).append('\n')
            append("   ").append(h.url).append('\n')
        }
    }.trimEnd()

    /** a request that needs the internet (news, weather, prices, "search …"). */
    private val NEEDS_WEB = Regex("(?i)新闻|新聞|头条|热搜|天气|天氣|气温|汇率|匯率|股价|股價|比分|最新|今天.*(发生|消息)|搜一下|搜索|搜搜|查一下.*(网|网上)|上网|联网|\\bnews\\b|weather|search the web|latest")

    fun needsWeb(text: String): Boolean = NEEDS_WEB.containsMatchIn(text)

    /** The tools that can reach the internet. */
    val NETWORK_TOOLS = setOf("web_search", "web_fetch", "browser")
}

/** the notice shown when the user asks for something online that the current mode cannot reach. Pure. */
object NetworkHint {
    const val CHAT_MODE = "对话模式不能联网：点输入框左上角的「智能体」即可搜索新闻、天气等最新信息"
    const val TOOLS_OFF = "联网工具都已关闭，模型无法上网：可在 设置 › 智能体 › 工具与权限 里开启「网页搜索」或「浏览器调用」"

    fun forRequest(text: String, agentMode: Boolean, online: Boolean): String? = when {
        !SearchText.needsWeb(text) -> null
        !agentMode -> CHAT_MODE
        !online -> TOOLS_OFF
        else -> null
    }
}
