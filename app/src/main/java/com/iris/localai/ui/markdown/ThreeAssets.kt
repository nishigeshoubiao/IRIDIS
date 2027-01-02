package com.iris.localai.ui.markdown

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Three.js r170 (MIT) bundled in `assets/three/` so model-written 3D scenes run in the
 * offline HTML preview. Any CDN URL that points at the `three` package (jsDelivr, unpkg, cdnjs,
 * esm.sh, Skypack, JSPM), whatever version it asks for, is served from the app; every other
 * external script stays blocked ([HtmlSandbox]).
 *
 * Assets (paths inside the package):
 *  - build/three.module.js — ES module (r170 three.module.min.js)
 *  - build/three.min.js    — classic script that sets `window.THREE`; 2.4.1: not shipped, generated from the
 *                            module at first use ([classicFromModule], ~690 KB less in the APK)
 *  - examples/jsm/{controls/OrbitControls,loaders/GLTFLoader,utils/BufferGeometryUtils}.js — ES modules (import bare `three`)
 *  - examples/js/… the same three as classic scripts (THREE.OrbitControls, THREE.GLTFLoader, THREE.BufferGeometryUtils)
 *
 * The preview document is loaded with base [BASE] so module scripts and the import map have a
 * real https origin; the bundled files are addressed as `https://iridis.local/three/<path>`.
 */
object ThreeAssets {
    const val BASE = "https://iridis.local/"
    const val HOST = "iridis.local"
    const val LOCAL_ROOT = BASE + "three/"
    const val MODULE = "build/three.module.js"
    const val CLASSIC = "build/three.min.js"
    const val JSM = "examples/jsm/"
    const val VERSION = "r170"

    val BUNDLED: Set<String> = setOf(
        MODULE, CLASSIC,
        "examples/jsm/controls/OrbitControls.js", "examples/jsm/loaders/GLTFLoader.js", "examples/jsm/utils/BufferGeometryUtils.js",
        "examples/js/controls/OrbitControls.js", "examples/js/loaders/GLTFLoader.js", "examples/js/utils/BufferGeometryUtils.js",
    )

    /** Hosts allowed in the preview's script-src (only `three` files are ever served from them). */
    val CDN_HOSTS = listOf(
        "cdn.jsdelivr.net", "fastly.jsdelivr.net", "gcore.jsdelivr.net", "testingcf.jsdelivr.net", "unpkg.com",
        "cdnjs.cloudflare.com", "esm.sh", "cdn.esm.sh", "cdn.skypack.dev", "ga.jspm.io", "jspm.dev",
    )

    private val PKG = Regex("^/three(?:@[^/]*)?(?:/(.*))?$")
    private val JSDELIVR = Regex("^/(?:npm/three(?:@[^/]*)?|gh/mrdoob/three\\.js(?:@[^/]*)?)(?:/(.*))?$")
    private val CDNJS = Regex("^/ajax/libs/three\\.js/[^/]+/(.*)$")
    private val JSPM = Regex("^/npm:three(?:@[^/]*)?(?:/(.*))?$")
    private val ESM_VER = Regex("^/v\\d+(/.*)$")
    private val ESM_BUILD = Regex("^(?:es20\\d\\d|esnext|denonext)/three(?:\\.development)?(?:\\.bundle)?\\.mjs$")

    /**
     * The canonical path inside the bundled package that [url] asks for ("build/three.module.js",
     * "examples/jsm/controls/OrbitControls.js", or a directory such as "examples/jsm/"), or null
     * when [url] is not a `three` file on a known CDN / the local root.
     */
    fun threePath(url: String): String? {
        val u = url.trim()
        val scheme = u.substringBefore("://", "").lowercase()
        if (scheme != "https" && scheme != "http") return null
        val afterScheme = u.substringAfter("://")
        val host = afterScheme.substringBefore('/').substringBefore(':').lowercase()
        var path = "/" + afterScheme.substringAfter('/', "")
        path = path.substringBefore('#').substringBefore('?')
        val rest: String? = when {
            host == HOST -> if (path.startsWith("/three/")) path.removePrefix("/three/") else return null
            host.endsWith("jsdelivr.net") -> JSDELIVR.find(path)?.let { it.groupValues[1] }
            host == "cdnjs.cloudflare.com" -> CDNJS.find(path)?.let { it.groupValues[1] }
            host == "ga.jspm.io" -> JSPM.find(path)?.let { it.groupValues[1] }
            host == "esm.sh" || host == "cdn.esm.sh" -> {
                val p = ESM_VER.find(path)?.groupValues?.get(1) ?: path
                PKG.find(p)?.let { it.groupValues[1] }
            }
            host in CDN_HOSTS -> PKG.find(path)?.let { it.groupValues[1] }
            else -> null
        }
        return rest?.let { canonical(it) }
    }

    private fun canonical(rest0: String): String? {
        val rest = rest0.trimStart('/')
        if (rest.isEmpty() || rest == "+esm" || ESM_BUILD.matches(rest)) return MODULE
        val r = when {
            rest.startsWith("addons/") -> JSM + rest.removePrefix("addons/")
            else -> rest
        }.removeSuffix("/+esm")
        val file = r.substringAfterLast('/')
        return when {
            r.endsWith("/") -> if (r == JSM || r == "examples/js/" || r == "build/") r else null
            r.startsWith("examples/jsm/") || r.startsWith("examples/js/") ->
                r.removeSuffix(".min.js").let { if (it.endsWith(".js")) it else "$it.js" }
            file in MODULE_FILES && (r == file || r == "build/$file") -> MODULE
            file in CLASSIC_FILES && (r == file || r == "build/$file") -> CLASSIC
            r == "src/Three.js" -> MODULE
            else -> null
        }
    }

    private val MODULE_FILES = setOf("three.module.js", "three.module.min.js", "three.core.js", "three.core.min.js", "three.mjs")
    private val CLASSIC_FILES = setOf("three.js", "three.min.js", "three.cjs")

    /** bundled paths that are not files in `assets/` but built at runtime ([open]). */
    val GENERATED: Set<String> = setOf(CLASSIC)

    /**
     * the classic build from the ES module: the module body wrapped in an IIFE, its single trailing
     * `export{a as B,…}` turned into `THREE = Object.assign(THREE || {}, {B:a,…})` on `self`/`globalThis`.
     * Byte-identical to the three.min.js shipped up to 2.4.0. Null when [module] does not look like the module build.
     */
    fun classicFromModule(module: String): String? {
        val at = module.lastIndexOf("export{")
        val end = module.lastIndexOf('}')
        val hdrEnd = module.indexOf("*/")
        if (at < 0 || end < at || hdrEnd < 0 || hdrEnd > at) return null
        val header = module.substring(0, minOf(hdrEnd + 3, module.length))
        val pairs = module.substring(at + "export{".length, end).split(',').filter { it.isNotBlank() }.joinToString(",") { p ->
            val parts = p.split(" as ")
            if (parts.size == 2) parts[1].trim() + ":" + parts[0].trim() else p.trim() + ":" + p.trim()
        }
        val g = "(typeof self!=='undefined'?self:globalThis)"
        return header + "(function(){'use strict';\n" + module.substring(0, at) + "\n;" + g + ".THREE=Object.assign(" + g + ".THREE||{},{" + pairs + "});})();\n"
    }

    @Volatile private var classicCache: java.lang.ref.SoftReference<ByteArray>? = null

    /** Opens the bundled [asset] (`three/…`, from [assetFor]); generated files are built from their source with [readAsset]. */
    fun open(asset: String, readAsset: (String) -> java.io.InputStream): java.io.InputStream {
        if (asset.removePrefix("three/") !in GENERATED) return readAsset(asset)
        val bytes = classicCache?.get() ?: run {
            val module = readAsset("three/$MODULE").use { it.readBytes().toString(Charsets.UTF_8) }
            (classicFromModule(module) ?: throw java.io.IOException("three.module.js has no export list")).toByteArray(Charsets.UTF_8)
                .also { classicCache = java.lang.ref.SoftReference(it) }
        }
        return java.io.ByteArrayInputStream(bytes)
    }

    /** The asset file (under `assets/`) to serve for [url], or null when it is not a bundled `three` file. */
    fun assetFor(url: String): String? = threePath(url)?.takeIf { it in BUNDLED }?.let { "three/$it" }

    /** Response headers for a served file: modules are fetched in CORS mode. */
    val HEADERS: Map<String, String> = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=86400")
    const val MIME = "text/javascript"

    private val URL_IN_TEXT = Regex("https?://[A-Za-z0-9.-]+(?::\\d+)?/[^\\s\"'`<>()\\\\]*")

    /** Rewrites every `three` CDN URL in [html] to its local address (other URLs are untouched). */
    fun rewrite(html: String): String = URL_IN_TEXT.replace(html) { m ->
        val p = threePath(m.value)
        if (p == null || m.value.startsWith(LOCAL_ROOT)) m.value else LOCAL_ROOT + p
    }

    private val IMPORTMAP = Regex("(<script\\b[^>]*\\btype\\s*=\\s*[\"']?importmap[\"']?[^>]*>)(.*?)(</script\\s*>)",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val MODULE_SCRIPT = Regex("<script\\b[^>]*\\btype\\s*=\\s*[\"']?module[\"']?",
        RegexOption.IGNORE_CASE)
    private val MODULE_BLOCK = Regex("<script\\b[^>]*\\btype\\s*=\\s*[\"']?module[\"']?[^>]*>(.*?)</script\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TEST_RENDER = Regex("TEST\\s+RENDER\\s+OK", RegexOption.IGNORE_CASE)
    private val USES_THREE = Regex("(?:from|import)\\s*\\(?\\s*[\"']three(?:/|[\"'])|$LOCAL_ROOT".replace(".", "\\."))

    val DEFAULT_IMPORTS: Map<String, String> = linkedMapOf(
        "three" to LOCAL_ROOT + MODULE,
        "three/addons/" to LOCAL_ROOT + JSM,
        "three/examples/jsm/" to LOCAL_ROOT + JSM,
    )

    /** 3.7.198：独立 HTML 给外部浏览器用的公网 CDN 映射（和内置 r170 对齐；不能写 iridis.local）。 */
    const val PUBLIC_CDN = "https://cdn.jsdelivr.net/npm/three@0.170.0/"
    val PUBLIC_IMPORTS: Map<String, String> = linkedMapOf(
        "three" to PUBLIC_CDN + MODULE,
        "three/addons/" to PUBLIC_CDN + JSM,
        "three/examples/jsm/" to PUBLIC_CDN + JSM,
    )
    /** 3.7.199：离线单文件把 three/已使用的 addons 内联成 data: URL 时需要的内置资源路径。 */
    private val OFFLINE_ASSETS: Map<String, String> = linkedMapOf(
        "three" to MODULE,
        "three/addons/controls/OrbitControls.js" to "examples/jsm/controls/OrbitControls.js",
        "three/addons/loaders/GLTFLoader.js" to "examples/jsm/loaders/GLTFLoader.js",
        "three/addons/utils/BufferGeometryUtils.js" to "examples/jsm/utils/BufferGeometryUtils.js",
        "three/examples/jsm/controls/OrbitControls.js" to "examples/jsm/controls/OrbitControls.js",
        "three/examples/jsm/loaders/GLTFLoader.js" to "examples/jsm/loaders/GLTFLoader.js",
        "three/examples/jsm/utils/BufferGeometryUtils.js" to "examples/jsm/utils/BufferGeometryUtils.js",
    )
    private val ADDON_REF = Regex("three/(?:addons|examples/jsm)/[A-Za-z0-9_./-]+\\.js")
    private val OFFLINE_MIME = "data:text/javascript;base64,"

    private val VIEWPORT_META = Regex("<meta\\b[^>]*\\bname\\s*=\\s*[\"']?viewport[\"']?[^>]*>", RegexOption.IGNORE_CASE)
    private val json = Json { prettyPrint = false }

    /** An import map (JSON) with the `three` entries added where [existing] lacks them; null when [existing] is not valid JSON. */
    fun mergeImportMap(existing: String): String? {
        val root = runCatching { json.parseToJsonElement(existing.trim().ifEmpty { "{}" }).jsonObject }.getOrNull() ?: return null
        val imports = runCatching { root["imports"]?.jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val merged = LinkedHashMap(imports)
        DEFAULT_IMPORTS.forEach { (k, v) -> if (k !in merged) merged[k] = JsonPrimitive(v) }
        val out = LinkedHashMap(root); out["imports"] = JsonObject(merged)
        return json.encodeToString(JsonObject.serializer(), JsonObject(out))
    }

    /** 页面里是否已有 import map（本地预览据此决定是否补一条内置 three 映射）。 */
    /** 3.7.194：只有位于首个 `<script type="module">` 之前的 import map 才会被浏览器接受。 */
    fun hasImportMap(html: String): Boolean {
        val map = IMPORTMAP.find(html) ?: return false
        val mod = MODULE_SCRIPT.find(html) ?: return true
        return map.range.first < mod.range.first
    }

    /** 3.7.195：静态检查 HTML 原文件本身的结构问题（本地预览的运行时注入会掩盖它们）。 */
    fun structureIssue(html: String): String? {
        val parts = ArrayList<String>()
        val maps = IMPORTMAP.findAll(html).toList()
        val firstModule = MODULE_SCRIPT.find(html)
        if (firstModule != null) {
            val late = maps.firstOrNull { it.range.first > firstModule.range.first }
            if (late != null) {
                parts += "importmap 位于第 ${lineOf(html, late.range.first)} 行，在首个 module 脚本（第 ${lineOf(html, firstModule.range.first)} 行）之后"
            }
        } else if (maps.isEmpty() && USES_THREE.containsMatchIn(html)) {
            parts += "缺少 importmap（裸模块名 three 无法解析）"
        }
        if (maps.isEmpty() && firstModule != null && USES_THREE.containsMatchIn(html)) {
            val m = "缺少 importmap（裸模块名 three 无法解析）"
            if (m !in parts) parts += m
        }
        MODULE_BLOCK.findAll(html).firstOrNull { TEST_RENDER.containsMatchIn(it.groupValues[1]) }?.let {
            parts += "第 ${lineOf(html, it.range.first)} 行仍保留 TEST 调试 module 脚本"
        }
        // 3.7.205：模型单轮输出被截断时，旧检查只看 importmap/TEST，截断文件、未闭合 script、
        // 语法错误、缺失渲染循环和挂在顶层的 updateX(dt) 全都检测不到，最后却被当成「验证通过」交付。
        val openScripts = Regex("<script\\b", RegexOption.IGNORE_CASE).findAll(html).count()
        val closeScripts = Regex("</script\\s*>", RegexOption.IGNORE_CASE).findAll(html).count()
        if (openScripts > closeScripts) {
            val lastOpen = Regex("<script\\b", RegexOption.IGNORE_CASE).findAll(html).lastOrNull()?.range?.first ?: 0
            parts += "HTML 被截断：第 ${lineOf(html, lastOpen)} 行的 <script> 没有闭合（缺少 ${openScripts - closeScripts} 个 </script>）"
        }
        if (html.contains("<html", true) && !Regex("</body\\s*>", RegexOption.IGNORE_CASE).containsMatchIn(html)) {
            parts += "HTML 未闭合：缺少 </body></html>，文件末尾可能被输出上限截断"
        }
        val moduleBlocks = MODULE_BLOCK.findAll(html).toList()
        val moduleCode = moduleBlocks.joinToString("\n") { it.groupValues[1] }
        if (moduleCode.isNotBlank()) {
            Regex("\\b0x[0-9a-fA-F]*[G-Zg-z_][A-Za-z0-9_]*").find(moduleCode)?.let { bad ->
                val at = html.indexOf(bad.value).coerceAtLeast(0)
                parts += "第 ${lineOf(html, at)} 行有非法十六进制颜色/数字「${bad.value.take(24)}」（JS 语法错误，整个 module 不会执行）"
            }
            // 3.7.210：括号不平衡时给出【未闭合括号的具体行号与源码行】。
            // 旧版只报「{=3」，浏览器 SyntaxError 又落在 </script> 末尾，本地模型只能从文件头盲读到尾
            // （上一版 38 步全部在读文件、0 次 edit）。逐块扫描 module 源码并用真实行号定位。
            val htmlLines = html.lines()
            moduleBlocks.forEachIndexed { bi, block ->
                val content = block.groupValues[1]
                val start = block.groups[1]?.range?.first ?: block.range.first
                val baseLine = lineOf(html, start)
                val cleanedBlock = stripJsForBalance(content)
                bracketBalanceIssue(cleanedBlock, baseLine, htmlLines)?.let { issue ->
                    parts += if (moduleBlocks.size > 1) "第 ${bi + 1} 个 module 脚本：$issue" else issue
                }
                // 3.7.217：浏览器报 Identifier 'x' has already been declared 时，直接给出重复声明的两处行号。
                duplicateTopLevelIssue(cleanedBlock, baseLine, htmlLines)?.let { issue ->
                    parts += if (moduleBlocks.size > 1) "第 ${bi + 1} 个 module 脚本：$issue" else issue
                }
            }
            val cleaned = stripJsForBalance(moduleCode)
            // 顶层直接出现的 updateX(dt);（不在任何函数/回调里）——即使语法修好也会在模块求值时 ReferenceError。
            var depth = 0
            for (rawLine in cleaned.lineSequence()) {
                val t = rawLine.trim()
                if (depth == 0 && Regex("^[A-Za-z_$][\\w$]*\\s*\\([^)]*\\bdt\\b[^)]*\\)\\s*;?$").matches(t)) {
                    parts += "module 顶层直接调用动画函数「${t.take(40)}」：未包在 requestAnimationFrame 循环里，会在场景构建前报错"
                    break
                }
                for (c in rawLine) when (c) { '{' -> depth++; '}' -> if (depth > 0) depth-- }
            }
            if (USES_THREE.containsMatchIn(html) && moduleCode.contains("WebGLRenderer")) {
                if (!moduleCode.contains("requestAnimationFrame")) parts += "缺少 requestAnimationFrame 渲染循环（页面不会持续绘制，可能一直黑屏）"
                if (!Regex("\\.render\\s*\\(").containsMatchIn(moduleCode)) parts += "没有调用 renderer.render(...)（画布从未绘制）"
            }
        }
        return parts.distinct().takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    /**
     * 3.7.210：扫描已去掉字符串/注释的 JS（保留换行），返回括号不平衡的精确定位。
     * 未闭合的括号按「最内层 → 最外层」列出起始行号与源码行，模型可直接 read 该行附近补齐。
     */
    private fun bracketBalanceIssue(cleaned: String, baseLine: Int, sourceLines: List<String>): String? {
        val stack = ArrayList<Pair<Char, Int>>()
        var line = baseLine
        var brace = 0
        var paren = 0
        var bracket = 0
        var mismatch: String? = null
        fun sourceAt(ln: Int): String = sourceLines.getOrNull(ln - 1)?.trim()?.take(76).orEmpty()
        for (ch in cleaned) {
            when (ch) {
                '\n' -> line++
                '{' -> { brace++; stack.add('{' to line) }
                '(' -> { paren++; stack.add('(' to line) }
                '[' -> { bracket++; stack.add('[' to line) }
                '}', ')', ']' -> {
                    val open = when (ch) { '}' -> '{'; ')' -> '('; else -> '[' }
                    when (ch) { '}' -> brace--; ')' -> paren--; else -> bracket-- }
                    val top = stack.removeLastOrNull()
                    if (top == null) {
                        if (mismatch == null) mismatch = "第 $line 行多出一个「$ch」（前面没有对应的「$open」）：${sourceAt(line)}"
                    } else if (top.first != open) {
                        if (mismatch == null) mismatch = "第 $line 行的「$ch」与第 ${top.second} 行未闭合的「${top.first}」不匹配（括号交叉或中间少写了右括号）：第 ${top.second} 行「${sourceAt(top.second)}」"
                    }
                }
            }
        }
        if (mismatch != null) return "module 脚本括号不匹配：$mismatch"
        if (stack.isEmpty() && brace == 0 && paren == 0 && bracket == 0) return null
        val sb = StringBuilder("module 脚本括号不完整（{=$brace, (=$paren, [=$bracket），代码被截断或缺少右括号")
        if (stack.isNotEmpty()) {
            val innermost = stack.takeLast(4).reversed()
            sb.append("；未闭合括号：")
            sb.append(innermost.joinToString("、") { (ch, ln) -> "第 $ln 行「${ch}」（${sourceAt(ln)}）" })
            val first = innermost.first().second
            sb.append("。最内层未闭合处最可能被截断：优先 read 第 ${(first - 8).coerceAtLeast(1)}–${first + 12} 行附近补齐缺失语句与右括号，不要从文件头逐段读到尾")
        } else {
            sb.append("；缺少对应的右括号，请优先检查数量为负的那类括号附近")
        }
        return sb.toString()
    }

    /**
     * 3.7.217：扫描顶层 const/let/class/function 重名声明（浏览器 module 严格执行，重名会让整页脚本不运行）。
     * 只在同一个 <script type="module"> 内比较；嵌套块内的同名变量、var 重复声明不算。
     */
    private fun duplicateTopLevelIssue(cleaned: String, baseLine: Int, sourceLines: List<String>): String? {
        val seenDecl = HashMap<String, Int>()
        val seenImport = HashMap<String, Int>()
        val dupsDecl = ArrayList<String>()
        val dupsImport = ArrayList<String>()
        var depth = 0
        var line = baseLine
        fun sourceAt(ln: Int): String = sourceLines.getOrNull(ln - 1)?.trim()?.take(70).orEmpty()
        val decl = Regex("""^(?:export\s+)?(?:(?:async\s+)?function|class|const|let)\s+([A-Za-z_$][\w$]*)""")
        for (raw in cleaned.lineSequence()) {
            val t = raw.trim()
            if (depth == 0) {
                if (t.startsWith("import ")) {
                    // 3.7.240：重复 import 同一绑定（import { RenderPass } 出现两次）同样是
                    // Identifier 'RenderPass' has already been declared，旧检查只认 const/let/function/class。
                    for (name in importBindings(t)) {
                        val prev = seenImport[name]
                        if (prev == null) seenImport[name] = line
                        else if (dupsImport.size < 3) dupsImport += "「$name」第 $line 行与第 $prev 行重复"
                    }
                } else decl.find(t)?.let { m ->
                    val name = m.groupValues[1]
                    val prev = seenDecl[name]
                    if (prev == null) seenDecl[name] = line
                    else if (dupsDecl.size < 3) dupsDecl += "「$name」第 $line 行与第 $prev 行重复（第 $line 行：${sourceAt(line)}）"
                }
            }
            for (ch in raw) when (ch) {
                '{' -> depth++
                '}' -> if (depth > 0) depth--
            }
            line++
        }
        if (dupsDecl.isEmpty() && dupsImport.isEmpty()) return null
        val sb = StringBuilder()
        if (dupsImport.isNotEmpty()) sb.append("重复 import：").append(dupsImport.joinToString("；"))
        if (dupsDecl.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append("；")
            sb.append("顶层声明重复：").append(dupsDecl.joinToString("；"))
        }
        return sb.append("。浏览器会报 Identifier has already been declared，整段 module 不会执行；" +
            "请用 edit(path, fromLine=重复出现的行号, toLine=该重复块结束行号, new=\"\") 整段删除只保留一份（line=N 只插入不替换，不要再用 line=N 插入相同内容）").toString()
    }

    /** 3.7.240：解析 `import X from`、`import * as X from`、`import { A, B as C } from` 声明的绑定名。 */
    private fun importBindings(line: String): List<String> {
        val m = Regex("""^import\s+(.+?)\s+from\s+['"][^'"]+['"]""").find(line) ?: return emptyList()
        val spec = m.groupValues[1].trim()
        val out = ArrayList<String>()
        Regex("""\*\s+as\s+([A-Za-z_$][\w$]*)""").find(spec)?.let { out += it.groupValues[1] }
        Regex("""\{([^}]*)\}""").find(spec)?.let { bm ->
            bm.groupValues[1].split(',').forEach { part ->
                val p = part.trim().removePrefix("type ").trim()
                if (p.isNotEmpty()) {
                    val n = p.substringAfter(" as ").trim()
                    if (Regex("""[A-Za-z_$][\w$]*""").matches(n)) out += n
                }
            }
        }
        val head = spec.substringBefore('{').substringBefore('*').substringBefore(',').trim()
        if (Regex("""[A-Za-z_$][\w$]*""").matches(head)) out += head
        return out.distinct()
    }

    /** 去掉 JS 注释与字符串/模板字面量（保留换行），供括号平衡与顶层调用检查使用。 */
    private fun stripJsForBalance(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val c = src[i]
            val n = if (i + 1 < src.length) src[i + 1] else '\u0000'
            when {
                c == '/' && n == '/' -> { while (i < src.length && src[i] != '\n') i++; if (i < src.length) { out.append('\n'); i++ } }
                c == '/' && n == '*' -> { i += 2; while (i + 1 < src.length && !(src[i] == '*' && src[i + 1] == '/')) { if (src[i] == '\n') out.append('\n'); i++ }; i = (i + 2).coerceAtMost(src.length) }
                c == '\'' || c == '"' || c == '`' -> {
                    val q = c; i++
                    while (i < src.length && src[i] != q) {
                        if (src[i] == '\\') i++
                        if (i < src.length && src[i] == '\n') out.append('\n')
                        i++
                    }
                    if (i < src.length) i++
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    private fun lineOf(s: String, index: Int): Int {
        var line = 1
        val end = index.coerceIn(0, s.length)
        for (i in 0 until end) if (s[i] == '\n') line++
        return line
    }

    fun importMapTag(): String = "<script type=\"importmap\">" +
        json.encodeToString(JsonObject.serializer(), JsonObject(mapOf("imports" to JsonObject(DEFAULT_IMPORTS.mapValues { JsonPrimitive(it.value) })))) +
        "</script>"

    /**
     * 3.7.194：把多份 import map（或模型追加在文件末尾的 import map）合并成一份；
     * 后一份只补充前一份没有的键，不覆盖内置 three 映射。
     */
    private fun mergeImportMaps(a: String, b: String): String? {
        val ra = runCatching { json.parseToJsonElement(a.trim()).jsonObject }.getOrNull() ?: return b
        val rb = runCatching { json.parseToJsonElement(b.trim()).jsonObject }.getOrNull() ?: return a
        val imports = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        runCatching { ra["imports"]?.jsonObject }.getOrNull()?.forEach { (k, v) -> imports[k] = v }
        runCatching { rb["imports"]?.jsonObject }.getOrNull()?.forEach { (k, v) -> if (k !in imports) imports[k] = v }
        val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        ra.forEach { (k, v) -> if (k != "imports") out[k] = v }
        out["imports"] = JsonObject(imports)
        return json.encodeToString(JsonObject.serializer(), JsonObject(out))
    }

    /**
     * Prepares an HTML preview: CDN `three` URLs → local, and ensures a single import map.
     * 3.7.194：HTML 规范要求 import map 必须出现在任何 `<script type="module">` 之前；
     * 小模型常把测试用 importmap 追加到文件末尾（第 691 行）而首个 module 脚本在第 14 行，
     * 浏览器会直接报 Failed to resolve module specifier "three" 并黑屏。此时把 importmap 提取、
     * 合并并从原位置删除，交给调用方注入到 `<head>` 最前面；只有“唯一的 map 且位于首个 module
     * 脚本之前”才原地合并并返回 null。
     */
    fun prepare(html: String): Pair<String, String?> {
        var base = rewrite(html)
        // 3.7.196：末尾追加的 TEST RENDER OK 调试 module 脚本会再创建一块纯色空 canvas
        // （背景 #1a2035），在手机上容易盖住/挤掉主场景；预览时只剔除主 module 之后的测试脚本。
        val modules = MODULE_BLOCK.findAll(base).toList()
        if (modules.size > 1) {
            val test = modules.drop(1).lastOrNull { TEST_RENDER.containsMatchIn(it.groupValues[1]) }
            if (test != null) base = base.removeRange(test.range)
        }
        val src = base
        val maps = IMPORTMAP.findAll(src).toList()
        if (maps.isEmpty()) return src to (if (USES_THREE.containsMatchIn(src)) importMapTag() else null)
        val firstModuleAt = MODULE_SCRIPT.find(src)?.range?.first ?: Int.MAX_VALUE
        val firstMapAt = maps.first().range.first
        if (maps.size == 1 && firstMapAt < firstModuleAt) {
            val merged = mergeImportMap(maps[0].groupValues[2])
            if (merged == null) {
                // 提前但 JSON 非法的 importmap：删掉旧标签，返回内置映射交给调用方注入 <head>。
                val cleaned = src.removeRange(maps[0].range)
                return cleaned to (if (USES_THREE.containsMatchIn(cleaned)) importMapTag() else null)
            }
            return src.replaceRange(maps[0].range, maps[0].groupValues[1] + merged + maps[0].groupValues[3]) to null
        }
        var merged: String? = null
        for (m in maps) {
            val one = mergeImportMap(m.groupValues[2]) ?: continue
            merged = if (merged == null) one else mergeImportMaps(merged, one)
        }
        var cleaned = src
        for (m in maps.reversed()) cleaned = cleaned.removeRange(m.range)
        // mergeImportMap 返回的是 JSON 内容；这里必须包回 <script type="importmap">…</script>，
        // 否则调用方把裸 JSON 注入 <head> 仍然无法解析 'three'。
        val tag = merged?.let { maps[0].groupValues[1] + it + maps[0].groupValues[3] }
            ?: if (USES_THREE.containsMatchIn(cleaned)) importMapTag() else null
        return cleaned to tag
    }

    /**
     * 3.7.198：把模型生成的 HTML 原文件整理成「外部浏览器也可以直接打开」的独立版本：
     *  - 删除追加在主 module 之后的 TEST 调试 module 脚本；
     *  - 合并全文件所有 importmap（末尾/多份/非法）成一份并放进 <head> 最前面，保证位于所有 module 脚本之前；
     *  - 把 `https://iridis.local/three/...`（仅 App 预览可访问）换成公网 jsDelivr CDN；
     *  - 缺少 three 映射时补上公网 CDN 映射，不要求模型下载 UMD/旧版 Three.js；
     *  - 缺少 viewport 时补 device-width，手机外部浏览器打开不会按 980px 缩放。
     * 返回 null 表示原文件已符合要求、无需改写。函数幂等：连续调用第二次返回 null。
     */
    fun standalone(html: String): String? = standaloneInternal(html, null)

    /**
     * 3.7.199：生成完全离线的单文件 HTML：把 three 和页面实际用到的 OrbitControls/GLTFLoader/
     * BufferGeometryUtils 以 `data:text/javascript;base64,...` 写进 importmap（浏览器按内容内联，
     * 不访问网络也不依赖 file:// 相对模块），外部浏览器断网打开也能渲染。
     * [readAsset] 按 `build/three.module.js` 这类包内路径返回字节；缺失时退回公网 CDN 版本。
     */
    fun standaloneOffline(html: String, readAsset: (String) -> ByteArray?): String? {
        val specs = LinkedHashSet<String>()
        specs += "three"
        val refs = ADDON_REF.findAll(html).map { it.value }.toSet()
        for ((spec, _) in OFFLINE_ASSETS) {
            if (spec != "three" && spec in refs) specs += spec
        }
        val dataImports = LinkedHashMap<String, String>()
        for (spec in specs) {
            val path = OFFLINE_ASSETS[spec] ?: return standalone(html)
            val bytes = runCatching { readAsset(path) }.getOrNull() ?: return standalone(html)
            dataImports[spec] = OFFLINE_MIME + java.util.Base64.getEncoder().encodeToString(bytes)
        }
        // 页面用了内置列表之外的 addon 时，未知模块仍需 CDN 兜底；否则不保留任何 three CDN 前缀。
        val unknownAddon = refs.any { it !in OFFLINE_ASSETS }
        return standaloneInternal(html, dataImports, dropCdnPrefix = !unknownAddon)
    }

    private fun standaloneInternal(
        html: String,
        dataImports: Map<String, String>?,
        dropCdnPrefix: Boolean = false,
    ): String? {
        var base = html.replace(LOCAL_ROOT, PUBLIC_CDN)
        val modules = MODULE_BLOCK.findAll(base).toList()
        if (modules.size > 1) {
            val test = modules.drop(1).lastOrNull { TEST_RENDER.containsMatchIn(it.groupValues[1]) }
            if (test != null) base = base.removeRange(test.range)
        }
        val maps = IMPORTMAP.findAll(base).toList()
        var mergedObj: JsonObject? = null
        for (m in maps) {
            val obj = standaloneMapObject(m.groupValues[2]) ?: continue
            mergedObj = if (mergedObj == null) obj else mergeStandaloneMaps(mergedObj, obj)
        }
        var cleaned = if (maps.isEmpty()) base else IMPORTMAP.replace(base, "")
        val uses = USES_THREE.containsMatchIn(cleaned)
        var merged = mergedObj
        val hasThreeKey = merged?.get("imports")?.let { runCatching { it.jsonObject.keys.any { k -> k == "three" || k.startsWith("three/") } }.getOrDefault(false) } ?: false
        if (merged == null && uses) merged = standaloneMapObject("{}")
        if (merged != null && (uses || hasThreeKey)) {
            val imports = LinkedHashMap<String, JsonElement>()
            runCatching { merged["imports"]?.jsonObject }.getOrNull()?.forEach { (k, v) -> imports[k] = v }
            if (dataImports != null) {
                // 已知的 three / addon 一律改用内联 data URL，覆盖旧 importmap 里的 CDN 地址。
                dataImports.forEach { (k, v) -> imports[k] = JsonPrimitive(v) }
                if (dropCdnPrefix) {
                    imports.remove("three/addons/")
                    imports.remove("three/examples/jsm/")
                }
            }
            PUBLIC_IMPORTS.forEach { (k, v) ->
                val skipPrefix = dataImports != null && dropCdnPrefix && (k == "three/addons/" || k == "three/examples/jsm/")
                if (k !in imports && !skipPrefix) imports[k] = JsonPrimitive(v)
            }
            val root = LinkedHashMap<String, JsonElement>()
            merged.forEach { (k, v) -> if (k != "imports") root[k] = v }
            root["imports"] = JsonObject(imports)
            merged = JsonObject(root)
        }
        val mapTag = merged?.let { "<script type=\"importmap\">" + json.encodeToString(JsonObject.serializer(), it) + "</script>" }.orEmpty()
        val viewportTag = if (VIEWPORT_META.find(cleaned) == null) "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" else ""
        val inject = mapTag + viewportTag
        if (inject.isNotEmpty()) cleaned = injectIntoHead(cleaned, inject)
        return if (cleaned == html) null else cleaned
    }

    private fun standaloneMapObject(text: String): JsonObject? {
        val root = runCatching { json.parseToJsonElement(text.trim().ifEmpty { "{}" }).jsonObject }.getOrNull() ?: return null
        val imports = LinkedHashMap<String, JsonElement>()
        runCatching { root["imports"]?.jsonObject }.getOrNull()?.forEach { (k, v) ->
            val nv = if (v is JsonPrimitive && v.isString) JsonPrimitive(publicUrl(v.content)) else v
            imports[k] = nv
        }
        val out = LinkedHashMap<String, JsonElement>()
        root.forEach { (k, v) -> if (k != "imports") out[k] = v }
        out["imports"] = JsonObject(imports)
        return JsonObject(out)
    }

    private fun publicUrl(value: String): String =
        if (value.startsWith(LOCAL_ROOT)) PUBLIC_CDN + value.removePrefix(LOCAL_ROOT) else value

    private fun mergeStandaloneMaps(a: JsonObject, b: JsonObject): JsonObject {
        val imports = LinkedHashMap<String, JsonElement>()
        runCatching { a["imports"]?.jsonObject }.getOrNull()?.forEach { (k, v) -> imports[k] = v }
        runCatching { b["imports"]?.jsonObject }.getOrNull()?.forEach { (k, v) -> if (k !in imports) imports[k] = v }
        val out = LinkedHashMap<String, JsonElement>()
        a.forEach { (k, v) -> if (k != "imports") out[k] = v }
        b.forEach { (k, v) -> if (k != "imports" && k !in out) out[k] = v }
        out["imports"] = JsonObject(imports)
        return JsonObject(out)
    }

    private fun injectIntoHead(html: String, inject: String): String {
        val head = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE).find(html)
        if (head != null) return html.substring(0, head.range.last + 1) + inject + html.substring(head.range.last + 1)
        val htmlTag = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE).find(html)
        if (htmlTag != null) return html.substring(0, htmlTag.range.last + 1) + "<head>" + inject + "</head>" + html.substring(htmlTag.range.last + 1)
        val doctype = Regex("^\\s*<!doctype\\b[^>]*>", RegexOption.IGNORE_CASE).find(html)
        if (doctype != null) return html.substring(0, doctype.range.last + 1) + inject + html.substring(doctype.range.last + 1)
        return inject + html
    }
}
