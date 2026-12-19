package com.iris.localai.agent.plugins

import android.content.Context
import com.iris.localai.agent.mcp.McpManager
import com.iris.localai.agent.mcp.McpServer
import com.iris.localai.agent.tools.SkillCatalog
import com.iris.localai.agent.tools.SkillInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.ZipInputStream

/** 插件里携带的技能（安装时写成 skills/<名字>/SKILL.md）。 */
@Serializable
data class PluginSkill(
    val name: String,
    val description: String = "",
    val body: String = "",
)

/** 插件预置的一个 MCP 服务器（安装时加进 MCP 服务列表）。 */
@Serializable
data class PluginMcp(
    val name: String,
    val url: String,
    val token: String = "",
    val headers: Map<String, String> = emptyMap(),
)

/**
 * 插件清单（plugin.json）。一个插件可以同时带：技能（SKILL.md）、MCP 服务器预设、说明信息。
 * 和 DSH Go 的插件目录/市场一样：可安装精选插件、从 URL 或本地 zip/JSON 安装、启用/禁用、卸载。
 */
@Serializable
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val description: String = "",
    val author: String = "",
    val homepage: String = "",
    val skills: List<PluginSkill> = emptyList(),
    val mcp: List<PluginMcp> = emptyList(),
    /** 3.7.35：DSH 轻量兼容标记：""=普通 IRIDIS 插件，compatible / partial / unsupported。 */
    val dshCompat: String = "",
    val dshNote: String = "",
    val dshPackage: String = "",
    val dshVersion: String = "",
    val dshJs: Boolean = false,
)

@Serializable
data class PluginState(
    val enabled: Boolean = true,
    val installedAt: Long = 0,
    val source: String = "local",
    val serverIds: List<String> = emptyList(),
)

@Serializable
data class PluginCatalogItem(
    val manifest: PluginManifest,
    val tags: List<String> = emptyList(),
    val official: Boolean = false,
    /** 在线插件的安装包直链（zip 或 plugin.json）；为空表示清单里直接带了完整技能，可离线安装。 */
    val downloadUrl: String = "",
    val sourceId: String = "",
    val sourceName: String = "",
)

@Serializable
data class PluginCatalog(val plugins: List<PluginCatalogItem> = emptyList())

/** 一个插件源：要么是内置精选（builtin=true），要么是一个在线 catalog.json 地址。 */
@Serializable
data class PluginSource(
    val id: String,
    val name: String,
    val url: String = "",
    val builtin: Boolean = false,
    val official: Boolean = false,
)

/** 插件源当前的拉取状态（供插件页显示）。 */
data class PluginSourceState(
    val source: PluginSource,
    val loading: Boolean = false,
    val error: String? = null,
    val items: List<PluginCatalogItem> = emptyList(),
    val fetchedAt: Long = 0,
)

/** 已安装插件的一行。 */
data class InstalledPlugin(
    val manifest: PluginManifest,
    val dir: File,
    val state: PluginState,
) {
    val skills: List<SkillInfo> get() = runCatching { SkillCatalog.scan(dir) }.getOrDefault(emptyList()).map {
        it.copy(source = "插件 ${manifest.name}")
    }
}

/**
 * IRIDIS 的插件管理器（文件目录 filesDir/plugins/<id>/）。
 *  - `plugin.json` 清单；`skills/<name>/SKILL.md` 技能；MCP 预设写进 McpManager（id = plg_<插件>_<名字>）。
 *  - 启用/禁用/卸载会同步开关/移除对应的 MCP 服务器，并让 SkillCatalog 失效重扫。
 */
class PluginManager(
    context: Context,
    private val mcp: () -> McpManager? = { null },
    private val onSkillsChanged: () -> Unit = {},
) {
    private val app = context.applicationContext ?: context
    private val root = File(app.filesDir, "plugins")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val stateFile = STATE_FILE
    private val manifestFile = MANIFEST_FILE
    private val sourcePrefs = app.getSharedPreferences("iris_plugin_sources", Context.MODE_PRIVATE)
    private val _plugins = MutableStateFlow(loadAll())
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()
    private val _sources = MutableStateFlow(loadSources())
    val sources: StateFlow<List<PluginSource>> = _sources.asStateFlow()
    private val _sourceStates = MutableStateFlow(buildSourceStates(_sources.value))
    val sourceStates: StateFlow<List<PluginSourceState>> = _sourceStates.asStateFlow()

    private fun defaultSources(): List<PluginSource> = listOf(defaultOfficialSource(), defaultExtensionSource())

    private fun loadSources(): List<PluginSource> {
        val raw = sourcePrefs.getString(KEY_SOURCES, null)
        if (raw == null) {
            val seed = defaultSources()
            sourcePrefs.edit().putString(KEY_SOURCES, Json { encodeDefaults = true }.encodeToString(ListSerializer(PluginSource.serializer()), seed))
                .putBoolean(KEY_DEFAULTS_V2, true).apply()
            return seed
        }
        var list = runCatching { Json { ignoreUnknownKeys = true }.decodeFromString(ListSerializer(PluginSource.serializer()), raw) }
            .getOrElse { defaultSources() }
            .filter { it.builtin || it.url.startsWith("http") }
        // 3.7.7: 老版本只内置了「IRIDIS 官方源」，升级后一次性补上新的内置源（扩展插件源）
        if (!sourcePrefs.getBoolean(KEY_DEFAULTS_V2, false)) {
            val missing = defaultSources().filter { d -> list.none { it.url == d.url } }
            if (missing.isNotEmpty()) {
                list = list + missing
                sourcePrefs.edit().putString(KEY_SOURCES, Json { encodeDefaults = true }.encodeToString(ListSerializer(PluginSource.serializer()), list)).apply()
            }
            sourcePrefs.edit().putBoolean(KEY_DEFAULTS_V2, true).apply()
        }
        // 3.7.9: 内置源目录升级为完整插件库：自动把旧默认源换到新地址，保留用户自己添加的源
        if (!sourcePrefs.getBoolean(KEY_DEFAULTS_V3, false)) {
            val replaced = list.filter { it.url !in LEGACY_DEFAULT_SOURCE_URLS }
            val missing = defaultSources().filter { d -> replaced.none { it.url == d.url } }
            list = replaced + missing
            sourcePrefs.edit().putString(KEY_SOURCES, Json { encodeDefaults = true }.encodeToString(ListSerializer(PluginSource.serializer()), list))
                .putBoolean(KEY_DEFAULTS_V3, true).apply()
        }
        return list
    }

    private fun saveSources(list: List<PluginSource>) {
        sourcePrefs.edit().putString(KEY_SOURCES, Json { encodeDefaults = true }.encodeToString(ListSerializer(PluginSource.serializer()), list)).apply()
        _sources.value = list
        // 保留已有源已拉取的插件和状态，只增删条目
        val old = _sourceStates.value.associateBy { it.source.id }
        _sourceStates.value = buildSourceStates(list, old)
    }

    private fun buildSourceStates(list: List<PluginSource>, old: Map<String, PluginSourceState> = emptyMap()): List<PluginSourceState> {
        // 「内置精选」（APK assets/plugins/catalog.json）永远作为第一个内置源显示，离线可用
        val builtin = PluginSource(id = BUILTIN_SOURCE_ID, name = "内置精选", url = "", builtin = true, official = true)
        val all = listOf(builtin) + list.filter { !it.builtin }
        return all.map { src ->
            old[src.id]?.let { prev ->
                if (prev.source.url != src.url) PluginSourceState(src, items = if (src.builtin) builtinCatalogItems() else emptyList(), fetchedAt = if (src.builtin) 1L else 0L)
                else prev.copy(source = src)
            } ?: PluginSourceState(src, items = if (src.builtin) builtinCatalogItems() else emptyList(), fetchedAt = if (src.builtin) 1L else 0L)
        }
    }

    private fun defaultOfficialSource() = PluginSource(id = "official", name = "IRIDIS 官方源", url = DEFAULT_SOURCE_URL, official = true)
    private fun defaultExtensionSource() = PluginSource(id = "iris-extra", name = "IRIDIS 扩展源", url = EXTENSION_SOURCE_URL, official = true)

    private fun builtinCatalogItems(): List<PluginCatalogItem> = runCatching {
        app.assets.open("plugins/catalog.json").bufferedReader().use { it.readText() }
            .let { json.decodeFromString(PluginCatalog.serializer(), it).plugins }
            .map { it.copy(sourceId = BUILTIN_SOURCE_ID, sourceName = "内置精选") }
    }.getOrDefault(emptyList())

    /** 内置精选插件目录（APK assets/plugins/catalog.json）。 */
    fun catalog(): List<PluginCatalogItem> = builtinCatalogItems()

    /** 添加一个在线插件源；返回新源（已存在则直接返回已有的）。 */
    @Synchronized
    fun addSource(rawUrl: String, rawName: String = ""): Result<PluginSource> = runCatching {
        val u = normalizeSourceUrl(rawUrl)
        val existing = _sources.value.firstOrNull { it.url == u }
        if (existing != null) return@runCatching existing
        val host = runCatching { URL(u).host.removePrefix("www.") }.getOrDefault("在线插件源")
        val name = rawName.trim().ifBlank { host }
        val src = PluginSource(id = "src_" + System.currentTimeMillis().toString(36) + (_sources.value.size + 1), name = name, url = u)
        saveSources(_sources.value + src)
        src
    }

    @Synchronized
    fun removeSource(id: String) {
        val src = _sources.value.firstOrNull { it.id == id } ?: return
        if (src.builtin) return
        saveSources(_sources.value.filter { it.id != id })
    }

    /** 内置的默认在线源（官方源 / 扩展源）被删掉时全部恢复回来。 */
    @Synchronized
    fun restoreDefaultSource() {
        val missing = defaultSources().filter { d -> _sources.value.none { it.url == d.url } }
        if (missing.isNotEmpty()) saveSources(_sources.value + missing)
    }

    private fun normalizeSourceUrl(raw: String): String {
        var u = raw.trim()
        require(u.isNotEmpty()) { "先填插件源地址" }
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        // GitHub 仓库主页自动猜测常见目录文件
        val m = Regex("^https?://github\\.com/([^/]+)/([^/#?]+)/?$").find(u)
        if (m != null) return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/main/catalog.json"
        return u
    }

    /** 刷新一个插件源（阻塞，IO 线程调用）。返回是否成功；结果写进 [sourceStates]。 */
    fun refreshSource(id: String): Boolean {
        val src = _sources.value.firstOrNull { it.id == id } ?: return false
        if (src.builtin) return true
        updateState(id) { it.copy(loading = true, error = null) }
        return try {
            val (bytes, _) = httpGet(src.url)
            val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF").trim()
            val items = parseCatalog(text, src)
            updateState(id) { it.copy(loading = false, error = null, items = items, fetchedAt = System.currentTimeMillis()) }
            true
        } catch (e: Throwable) {
            val msg = e.message ?: e.javaClass.simpleName
            updateState(id) { it.copy(loading = false, error = msg) }
            false
        }
    }

    /** 刷新所有在线源；[force]=false 时 5 分钟内已成功拉取过的源跳过。 */
    fun refreshAll(force: Boolean = false) {
        val now = System.currentTimeMillis()
        for (st in _sourceStates.value) {
            if (st.source.builtin) continue
            if (!force && st.fetchedAt > 0 && now - st.fetchedAt < 5 * 60_000L && st.error == null) continue
            refreshSource(st.source.id)
        }
    }

    @Synchronized
    private fun updateState(id: String, block: (PluginSourceState) -> PluginSourceState) {
        _sourceStates.value = _sourceStates.value.map { if (it.source.id == id) block(it) else it }
    }

    /** 解析插件源目录：支持 `{ "plugins": [...] }` 或直接数组；每项可以是带 manifest 的目录项，也可以直接是 plugin.json。 */
    private fun parseCatalog(text: String, src: PluginSource): List<PluginCatalogItem> {
        val root = runCatching { json.parseToJsonElement(text) }.getOrElse { error("插件源返回的不是 JSON") }
        val arr: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> root["plugins"] as? JsonArray ?: error("插件源目录里缺少 plugins 数组")
            else -> error("插件源目录格式不对")
        }
        val items = ArrayList<PluginCatalogItem>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val mfObj = obj["manifest"] as? JsonObject ?: obj
            val mf = runCatching { json.decodeFromJsonElement(PluginManifest.serializer(), mfObj) }.getOrNull() ?: continue
            if (mf.id.isBlank() || mf.name.isBlank()) continue
            val dlRaw = listOf("downloadUrl", "download_url", "download", "zip", "file", "url")
                .firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.contentOrNull?.takeIf { v -> v.isNotBlank() } } ?: ""
            val dl = if (dlRaw.isBlank()) "" else runCatching { URI(src.url).resolve(dlRaw).toString() }.getOrDefault(dlRaw)
            val tags = (obj["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            val official = (obj["official"] as? JsonPrimitive)?.booleanOrNull ?: src.official
            items += PluginCatalogItem(manifest = mf, tags = tags, official = official, downloadUrl = dl, sourceId = src.id, sourceName = src.name)
        }
        if (arr.isNotEmpty() && items.isEmpty()) error("插件源里没有可用的插件")
        return items
    }

    /** 安装/更新插件市场里的一个插件：有 downloadUrl 就现下载安装包在线安装。 */
    fun installFromSource(item: PluginCatalogItem): Result<InstalledPlugin> {
        val label = "插件源:${item.sourceName.ifBlank { "在线" }}"
        return if (item.downloadUrl.isNotBlank()) installFromUrl(item.downloadUrl, label)
        else install(item.manifest, label)
    }

    @Volatile private var legacyCleaned = false

    /** 3.7.6: 清掉旧版「以图搜图（Google Lens）」插件（id=image-search）及它加进来的 MCP 服务。 */
    private fun cleanupLegacy() {
        if (legacyCleaned) return
        legacyCleaned = true
        val dir = File(root, "image-search")
        if (!dir.exists()) return
        val ids = runCatching {
            val f = File(dir, stateFile)
            if (f.isFile) json.decodeFromString(PluginState.serializer(), f.readText()).serverIds else emptyList()
        }.getOrDefault(emptyList()).ifEmpty { listOf("plg_image-search_google-lens") }
        runCatching { mcp()?.let { m -> ids.forEach { sid -> runCatching { m.delete(sid) } } } }
        dir.deleteRecursively()
    }

    private fun loadAll(): List<InstalledPlugin> {
        cleanupLegacy()
        val dirs = root.listFiles()?.filter { it.isDirectory && it.name != "image-search" } ?: return emptyList()
        return dirs.mapNotNull { d ->
            val mf = File(d, manifestFile).takeIf { it.isFile } ?: return@mapNotNull null
            val manifest = runCatching { json.decodeFromString(PluginManifest.serializer(), mf.readText()) }.getOrNull() ?: return@mapNotNull null
            val st = File(d, stateFile).let { f ->
                if (f.isFile) runCatching { json.decodeFromString(PluginState.serializer(), f.readText()) }.getOrNull() else null
            } ?: PluginState(installedAt = d.lastModified(), source = "local")
            InstalledPlugin(manifest, d, st)
        }.sortedBy { it.manifest.name }
    }

    private fun reload() {
        _plugins.value = loadAll()
        onSkillsChanged()
    }

    /** 所有已启用插件提供的技能（并入内置技能目录）。 */
    fun skills(): List<SkillInfo> = _plugins.value.filter { it.state.enabled }.flatMap { p ->
        runCatching { SkillCatalog.scan(p.dir) }.getOrDefault(emptyList()).map { it.copy(source = "插件 ${p.manifest.name}") }
    }

    fun installed(id: String): InstalledPlugin? = _plugins.value.firstOrNull { it.manifest.id == id }

    /** 安装（或更新）一个插件。带 token 的 MCP 预设会写进加密存储；默认自动启用。 */
    fun install(manifest: PluginManifest, source: String, extraFiles: Map<String, ByteArray> = emptyMap()): Result<InstalledPlugin> = runCatching {
        val id = validateId(manifest.id)
        val dir = File(root, id)
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        // 1) 写额外文件（zip 里带的脚本/模板/skills 等），路径做穿越保护
        for ((rel, bytes) in extraFiles) {
            val safe = safeRel(rel) ?: continue
            if (safe == manifestFile || safe == stateFile) continue
            if (safe.endsWith("SKILL.md", ignoreCase = true) || bytes.size <= 400_000) {
                val f = File(dir, safe)
                if (!f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
                f.parentFile?.mkdirs()
                f.writeBytes(bytes)
            }
        }
        // 2) 清单里的 skills 写成 skills/<slug>/SKILL.md（同名文件已存在则不覆盖）
        for (s in manifest.skills) {
            val slug = slugify(s.name).ifEmpty { "skill" + (dir.listFiles()?.size ?: 0) }
            val f = File(dir, "skills/$slug/SKILL.md")
            if (f.isFile) continue
            f.parentFile?.mkdirs()
            f.writeText("---\nname: ${s.name}\ndescription: ${s.description}\n---\n\n${s.body.trim()}\n")
        }
        // 3) 写清单
        File(dir, manifestFile).writeText(json.encodeToString(PluginManifest.serializer(), manifest.copy(id = id)))
        // 4) 注册 MCP 服务器
        val serverIds = ArrayList<String>()
        val m = mcp()
        if (m != null) for ((i, s) in manifest.mcp.withIndex()) {
            if (s.name.isBlank() || s.url.isBlank()) continue
            val sid = "plg_${id}_${slugify(s.name).ifEmpty { i.toString() }}"
            serverIds += sid
            val server = McpServer(id = sid, name = s.name, url = s.url.trim(), enabled = true)
            runCatching { m.upsert(server, s.token, s.headers) }
        }
        // 5) 状态
        val st = PluginState(enabled = true, installedAt = System.currentTimeMillis(), source = source, serverIds = serverIds)
        File(dir, stateFile).writeText(json.encodeToString(PluginState.serializer(), st))
        reload()
        // 6) 有 token 的 MCP 服务器后台刷新工具列表（没 token 的等用户到 MCP 页填写后点测试连接）
        val mgr = m
        if (mgr != null) for ((sid, s) in serverIds.zip(manifest.mcp)) {
            if (s.token.isNotBlank()) Thread { runCatching { mgr.refresh(sid) } }.apply { isDaemon = true; start() }
        }
        InstalledPlugin(manifest.copy(id = id), dir, st)
    }

    fun setEnabled(id: String, on: Boolean) {
        val p = installed(id) ?: return
        val st = p.state.copy(enabled = on)
        val dir = File(root, id)
        dir.mkdirs()
        File(dir, stateFile).writeText(json.encodeToString(PluginState.serializer(), st))
        mcp()?.let { m -> st.serverIds.forEach { sid -> runCatching { m.update(sid) { s -> s.copy(enabled = on) } } } }
        reload()
    }

    fun uninstall(id: String) {
        val p = installed(id)
        val serverIds = p?.state?.serverIds ?: emptyList()
        mcp()?.let { m -> serverIds.forEach { sid -> runCatching { m.delete(sid) } } }
        File(root, id).deleteRecursively()
        reload()
    }

    /**
     * 3.7.35：安装 DSH 插件 .tgz（轻量兼容）。
     * 只迁移包内的 SKILL.md 技能/提示词包与远程 MCP 配置；JS 插件逻辑不执行并在清单中标记。
     */
    fun installDshTgz(
        bytes: ByteArray, source: String,
        title: String = "", description: String = "", author: String = "",
    ): Result<InstalledPlugin> = runCatching {
        val m = DshLite.readTgz(bytes, title, description, author)
        install(m.manifest, source, m.extraFiles).getOrThrow()
    }

    /** 从 DSH 市场条目下载 npm .tgz 并做轻量迁移安装（阻塞，IO 线程调用）。 */
    fun installDshMarketItem(item: com.iris.localai.agent.plugins.DshMarketItem): Result<InstalledPlugin> = runCatching {
        val bytes = DshLite.downloadTgz(item)
        val m = DshLite.readTgz(bytes, item.title, item.description, item.author)
        install(m.manifest, "DSH 市场：${item.name}@${item.version}", m.extraFiles).getOrThrow()
    }

    /** 从 zip 字节安装：支持根目录或单层文件夹里的 plugin.json；没有清单但有 SKILL.md 时自动生成清单。 */
    fun installZip(bytes: ByteArray, source: String): Result<InstalledPlugin> = runCatching {
        val entries = unzip(bytes)
        require(entries.isNotEmpty()) { "压缩包是空的" }
        val manifestKey = entries.keys.filter { it.equals(manifestFile, true) || it.endsWith("/$manifestFile", true) }
            .minByOrNull { it.count { c -> c == '/' } }
        if (manifestKey != null) {
            val prefix = manifestKey.removeSuffix(manifestFile).trimEnd('/').let { if (it.isEmpty()) "" else "$it/" }
            val files = HashMap<String, ByteArray>()
            for ((k, v) in entries) {
                val rel = if (prefix.isNotEmpty() && k.startsWith(prefix)) k.removePrefix(prefix) else k
                if (rel.isNotBlank() && !rel.startsWith("__MACOSX/")) files[rel] = v
            }
            val manifestBytes = files[manifestFile] ?: error("缺少 plugin.json")
            val manifest = decodeManifest(manifestBytes)
            return@runCatching install(manifest, source, files - manifestFile).getOrThrow()
        }
        // 单个 SKILL.md（或 skills/ 目录）也能作为插件安装
        val skillKeys = entries.keys.filter { it.endsWith("/SKILL.md", true) }
        require(skillKeys.isNotEmpty()) { "压缩包里没有 plugin.json，也没有 SKILL.md" }
        val first = skillKeys.minByOrNull { it.count { c -> c == '/' } }!!
        val text = String(entries[first]!!, Charsets.UTF_8)
        val (meta, body) = SkillCatalog.frontMatter(text)
        val folder = first.substringBeforeLast("/", "").substringAfterLast("/").ifBlank { "plugin" }
        val name = meta["name"]?.takeIf { it.isNotBlank() } ?: folder
        val id = slugify(meta["id"] ?: folder).take(32).ifEmpty { "plugin-" + System.currentTimeMillis() % 100000 }
        val manifest = PluginManifest(
            id = id, name = name, description = meta["description"].orEmpty(), author = meta["author"].orEmpty(),
            skills = listOf(PluginSkill(name, meta["description"].orEmpty(), body)),
        )
        install(manifest, source, entries.filterKeys { it != first }).getOrThrow()
    }

    /** 从 URL 安装：.zip 当压缩包，其它当 plugin.json。阻塞（IO 线程调用）。 */
    fun installFromUrl(url: String, sourceLabel: String? = null): Result<InstalledPlugin> = runCatching {
        val u = url.trim()
        require(u.startsWith("http://") || u.startsWith("https://")) { "请输入 http(s) 开头的地址" }
        val src = sourceLabel ?: "url:$u"
        val (bytes, type) = httpGet(u)
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) return@runCatching installDshTgz(bytes, "DSH 网址：$u").getOrThrow()
        if (bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) return@runCatching installZip(bytes, src).getOrThrow()
        if (u.substringBefore('?').endsWith(".zip", true)) return@runCatching installZip(bytes, src).getOrThrow()
        val manifest = decodeManifest(bytes)
        install(manifest, src).getOrThrow()
    }

    private fun decodeManifest(bytes: ByteArray): PluginManifest {
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        return runCatching { json.decodeFromString(PluginManifest.serializer(), text) }
            .getOrElse { error("plugin.json 格式不对：${it.message}") }
    }

    private fun httpGet(url: String): Pair<ByteArray, String> {
        var current = url
        repeat(4) {
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000; readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "IRIDIS-PluginManager/1.0")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: error("HTTP $code 没有跳转地址")
                current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                c.disconnect(); return@repeat
            }
            if (code !in 200..299) {
                val msg = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()?.take(120)
                c.disconnect()
                error("下载失败：HTTP $code" + (msg?.let { " $it" } ?: ""))
            }
            val len = c.contentLengthLong
            require(len <= MAX_DOWNLOAD) { "插件包太大（上限 6MB）" }
            val out = ByteArrayOutputStream()
            c.inputStream.use { ins ->
                val buf = ByteArray(16 * 1024); var n: Int
                while (true) {
                    n = ins.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    require(out.size() <= MAX_DOWNLOAD) { "插件包太大（上限 6MB）" }
                }
            }
            val type = c.contentType.orEmpty()
            c.disconnect()
            return out.toByteArray() to type
        }
        error("跳转次数太多")
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { z ->
            var total = 0L
            var count = 0
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                if (++count > 200) error("压缩包文件太多")
                val name = e.name.replace('\\', '/').trimStart('/')
                if (name.isEmpty() || name.contains("..")) continue
                val buf = ByteArray(8 * 1024)
                val baos = ByteArrayOutputStream()
                var n: Int
                while (true) {
                    n = z.read(buf); if (n < 0) break
                    baos.write(buf, 0, n)
                    total += n
                    if (total > MAX_DOWNLOAD) error("压缩包解压后太大（上限 6MB）")
                }
                out[name] = baos.toByteArray()
            }
        }
        return out
    }

    companion object {
        private const val MANIFEST_FILE = "plugin.json"
        private const val STATE_FILE = ".plugin_state.json"
        private const val MAX_DOWNLOAD = 6 * 1024 * 1024
        private const val KEY_SOURCES = "sources_v1"
        private const val BUILTIN_SOURCE_ID = "builtin"
        private const val KEY_DEFAULTS_V2 = "defaults_v2"
        private const val KEY_DEFAULTS_V3 = "defaults_v3"
        private val LEGACY_DEFAULT_SOURCE_URLS = setOf(
            "https://aka.doubaocdn.com/s/uxYTOwOdv3", "https://aka.doubaocdn.com/s/5IQb2QSyt4",
            "https://aka.doubaocdn.com/s/LWpz4Q2Q1C", "https://aka.doubaocdn.com/s/UuGaW7pUG7",
        )
        const val DEFAULT_SOURCE_URL = "https://aka.doubaocdn.com/s/KVMKU9AMYb"
        const val EXTENSION_SOURCE_URL = "https://aka.doubaocdn.com/s/ZmLrLNmIRW"
        val DEFAULT_SOURCE_URLS = listOf(DEFAULT_SOURCE_URL, EXTENSION_SOURCE_URL)
        private val ID_RE = Regex("[a-z0-9][a-z0-9._-]{1,40}")

        fun validateId(id: String): String {
            val v = id.trim().lowercase()
            require(ID_RE.matches(v)) { "插件 id 不合法：只能用 a-z 0-9 . _ -（2~41 个字符）" }
            return v
        }

        fun slugify(s: String): String = s.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        fun safeRel(rel: String): String? {
            val n = rel.replace('\\', '/').trim().trimStart('/')
            if (n.isEmpty() || n.contains("..") || n.contains(':')) return null
            return n
        }
    }
}