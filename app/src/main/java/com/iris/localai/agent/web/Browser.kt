package com.iris.localai.agent.web

import com.iris.localai.util.TokenEstimator
import com.iris.localai.agent.core.*
import com.iris.localai.agent.tools.*
import com.iris.localai.agent.workspace.*
import kotlinx.serialization.json.JsonObject
import java.io.File

/** one look at a page: what the model reads. */
data class PageSnapshot(val title: String, val url: String, val lines: List<String>)

/** The browser the `browser` tool drives; injected so the tool stays testable on the JVM. */
interface BrowserDriver {
    fun open(url: String): PageSnapshot
    /** 3.7.66: 当前页面 URL（用于识别误入的投稿/创作中心页等）。 */
    fun currentUrl(): String = ""
    fun snapshot(): PageSnapshot
    /** Clicks element [id] (the number shown as `[id]`); null = no such element. */
    fun click(id: Int): PageSnapshot?
    /** Types into element [id]; [submit] presses enter / submits its form. null = no such element. */
    fun type(id: Int, text: String, submit: Boolean): PageSnapshot?
    fun back(): PageSnapshot
    /** 3.7.46: clicks the visible element whose label matches [text] (for pages whose DOM has no button selector). */
    fun clickText(text: String): PageSnapshot? = null
    /** 3.7.46: scrolls the page by a viewport (direction: down / up / top / bottom). */
    fun scroll(direction: String): PageSnapshot? = null
    /** 3.7.46: finds an input by its label/placeholder and returns its element id (or null). */
    fun findInput(label: String): Int? = null
    /** 3.7.43: downloads [url] into Download/IRIDIS/downloads and returns a short human line. */
    fun download(url: String): String = throw UnsupportedOperationException("下载不可用")
    /** name of the last file this browser downloaded (null when none). */
    fun lastDownloadName(): String? = null
    fun lastDownloadMessage(): String? = null
    fun lastDownloadSucceeded(): Boolean = false
    /** 3.7.48: 截取当前画面给带视觉的模型看（最后一次点击处画红圈）；返回本机 JPEG 路径，失败 null。 */
    fun screenshot(): String? = null
    /** 3.7.233: 本地预览截图后的文字画面信息（截图尺寸、视口、画布显示尺寸/是否铺满、已渲染帧数）。 */
    fun shotInfo(): String? = null
    /** 3.7.48: 按截图相对坐标 [x],[y] ∈ [0,1] 点一下（真实触摸事件，能点图片/视频封面/图标）；返回新快照，失败 null。 */
    fun tap(x: Float, y: Float): PageSnapshot? = null
    /** 3.7.54: 在当前焦点/上次输入的框上按键（默认 Enter）——评论框输入后按回车发送。 */
    fun press(key: String): PageSnapshot? = null
    /** 3.7.54: 上一次 clickText 被拦下时的原因（如把发弹幕的「发送」当成评论提交拦下）。 */
    fun lastClickBlocked(): String? = null
    /** 3.7.57: 最近一次 type(submit=true) / press(Enter) 提交评论的结果说明（是否真的点到发布/输入框有没有清空）。 */
    fun lastSubmitNote(): String? = null
}

/**
 * 1.11.0 `browser`: a real in-app browser (WebView: JavaScript, cookies, logins) for the agent.
 * Pages are shown as text with numbered elements (`[3] link "新闻"`, `[7] input:search "搜索"`), so
 * a 4B model with a 4096-token context can read and act on them. Long pages come in parts
 * (`page` 1, 2, …). Off by default; asks before each call by default (it can submit forms).
 */
private fun shotInfoBlock(info: String?): String =
    if (info.isNullOrBlank()) "" else "\n$info\n本地预览整屏截图里，天空、道路、斑马线、灯光反光都属于场景的一部分；主体在画面里偏小/偏大/偏近/偏俯视都只是当前默认视角，不代表渲染区域缩小，也不要怀疑 canvas 尺寸、devicePixelRatio 或重复画布。如果页面有 OrbitControls 或用户可拖拽旋转缩放，构图由用户自己调整，不是 bug：不要为了「主体居中/露出更多街景」去改 camera.position/fov/controls.target，也不要反复 open/shot 调视角；确认画布尺寸与帧数正常、无脚本错误、用户要求的内容已实现即可。只有用户明确要求改初始视角或画面黑屏/主体完全不可见时才动相机。如果文字快照只是空白/加载中，但本画面信息写着「真实画布显示」且已渲染帧数 > 0，说明页面在正常渲染，不是黑屏，也不要因此改代码或添加调试脚本。"

object BrowserTool : AgentTool {
    override val group = ToolGroup.WEB
    override val name = "browser"
    override val label = "浏览器调用"
    override val description = "让智能体直接操控内置浏览器：打开网页、点击（按元素编号 id、按文字如 点赞、或带视觉的模型按截图坐标 x+y 点击图片/图标）、输入、滚动、返回、看图、下载文件（支持 JavaScript 和登录）。普通查资料请用网页搜索，不需要它。"
    override val promptLine = "browser(action: open|read|click|type|press|scroll|back|shot|download, url?, id?, text?, x?, y?, submit?, key?): drive the in-app browser; read lists clickable elements (including comment boxes / buttons inside dynamic sections, shown as input:rich; inputs are tagged ←评论框 or ←弹幕框, buttons tagged （发弹幕，不是评论）); click takes id OR text (label like 点赞) OR x+y (0-1000 relative screenshot coords — click images/icons/cards); type(id=…, text=…, submit?: bool) fills input:rich/textarea boxes — id 只填纯数字（如 44，不要写 [44]）；评论内容必须逐字照用户要求：用户说「评论三个狗头」= 发一条评论，内容为 [doge][doge][doge]（B站狗头表情代码是 [doge]，三个狗头就是三个 [doge] 连写；不要换成「哈哈/笑哭」，也不要拆成三条评论）；用户让评论其他文字就原样照抄、不要改写；发 B站评论最稳的做法：先 read 找标着「←评论框」的输入框（placeholder 常是「天青色等烟雨，评论区在等你」），然后一步 browser(action=type, id=评论框编号, text=评论内容, submit=true)：工具会自动在评论区找「发布」按钮点击（找不到会自动往下滚再找，仍找不到就按 Ctrl+Enter/回车），结果末尾的 [提交结果] 会写明是否点到、输入框是否已清空；提交后看最新截图/快照确认输入框已空并且评论列表里出现了你发的评论，没出现就 scroll(direction=down) 后 read 找「发布」点 click(text=发布) 或按截图坐标 click(x,y) 点蓝色「发布」按钮，直到真的发出去；NEVER click the 发送 button at the top of the page (that sends 弹幕, not a comment); press(key=Enter) presses Enter on the focused/last typed box (自动优先点旁边的发布/提交按钮，找不到才回车); scroll(direction: down|up|top|bottom); shot = look at the page again; with a vision model open/click/type/scroll/back return a screenshot automatically only for canvas/blank/error pages, local HTML preview open, and click(x,y) (red ring = where you clicked; grid lines mark 250/500/750); ordinary successful DOM actions and read return text snapshot only for speed — call action=shot when you need to see the page to verify or find an icon; when looking for a video/article, prefer links tagged [视频] (href has /video/BV…) and avoid cards tagged [活动/广告/推广，不是视频] or 直播 — if you land on an activity/ad page by mistake, call browser(action=back) and pick a real [视频] link instead of asking the user; download waits until finished and reports the real size or failure — only say 下载完成 when the tool says so; when the user already gave a URL, open that exact URL with browser(action=open, url=…) instead of searching, and on search results click the matching link (browser(action=click, id=…)) instead of answering from snippets; to download a repo APK, open the repo page, click Releases, then in the Assets list click the blue .apk filename link (or browser download that link) — do NOT click the version/release heading and never ask the user where the download button is; if the snapshot has no .apk link yet, read or scroll and read again; on a GitHub repo homepage use the right-side Releases / latest-version link shown in 【重点链接】 (never click a made-up name like IRIDIS.apk); only report success after the download tool confirms it; in-site search (e.g. the Bilibili homepage search box): use browser(action=type, id=搜索框编号, text=关键词, submit=true) (or type then press Enter) — the tool actually submits the search and waits for the results page; confirm the page title/URL changed to search results with video results before saying 搜到了, if it is still the homepage just retry submitting instead of claiming results appeared; to preview a local HTML file you wrote, call browser(action=\"open\", url=\"文件名.html 或完整路径\") — local files are served automatically on 127.0.0.1 so relative JS/CSS/ES modules/fetch work; Three.js r170 is built in (use `import ... from 'three'` and `'three/addons/controls/OrbitControls.js'` / `'three/addons/loaders/GLTFLoader.js'` / `'three/addons/utils/BufferGeometryUtils.js'` directly — no CDN needed, and never switch to file://); ONLY those three addons are bundled — do NOT import OutlineEffect / EffectComposer / RenderPass / UnrealBloomPass / OutputPass or other unbundled addons (they fall back to remote CDN and fail on slow/offline networks); implement outlines with an inverted-hull backside mesh and glow with emissive/basic materials or sprite halos instead; do NOT start an HTTP server or rewrite everything into one giant HTML, and do NOT use file:// with web/web_fetch; if a local page shows [页面脚本错误]/[脚本错误], do NOT keep calling open again — the error already includes ±6 source lines with >> marking the error line, so edit that JS/HTML file directly around >> (do not read the whole file), then open once more to verify; if a local page returns (empty page) WITHOUT any script error, that is only a loading snapshot, not a code bug — do NOT edit the file, do NOT add debug/error-capture scripts, and do NOT keep reopening; call browser(action=\"read\") or browser(action=\"shot\") once after it settles, and if [画布] with 已渲染帧数>0 appears the page is rendering normally; [画布] means the page draws on canvas (text snapshot is empty by design); always open a local HTML by its file name (e.g. rainy_convenience_store.html), never hardcode or reuse an old 127.0.0.1:port address; if the tool result/page title says 网页无法打开, the page did NOT load — never claim you saw the scene or that it rendered normally; 本地预览页的 [画布] 只统计真实画布（内部 2D 镜像层已隐藏），显示尺寸=视口且已渲染帧数>0 就是渲染正常——不要因为截图里便利店等主体偏小/偏暗或偏俯视就怀疑重复 canvas/renderer/devicePixelRatio 尺寸坏了；天空、道路、斑马线、反光都属于场景，主体偏大/偏小/偏近只是当前默认视角；带 OrbitControls 的 3D 页面用户可自行拖拽缩放，不要为了构图反复改相机参数或反复 open/shot，确认画布比例/帧数正常和无脚本错误后继续做用户要求的内容"
    override val risk = ToolRisk.NETWORK
    // 3.7.43: no longer gated by 联网搜索 — on by default, allowed without asking, so the agent can
    // freely navigate/click/type/download. The user can watch it from the notification or the launcher shortcut.
    override val defaultPermission: Permission = Permission.ALLOW

    override fun run(args: JsonObject, env: ToolEnv): ToolResult {
        val b = env.browser ?: return ToolResult(false, "Error: browser not available", "不可用")
        val action = (Args.str(args, "action", "op", "do") ?: if (Args.str(args, "url") != null) "open" else "read").trim().lowercase()
        val page = (Args.int(args, "page", "part") ?: 1).coerceAtLeast(1)
        val id = Args.int(args, "id", "element", "index", "ref")
        // 3.7.66: 误点了 B站顶部的「投稿」进入创作中心上传页后，别再往这个页面输入/点击；先回去。
        val curUrl = runCatching { b.currentUrl() }.getOrDefault("")
        if (BrowserText.isUploadPage(curUrl) && !BrowserText.wantsUpload(env.userText) &&
            action !in setOf("open", "goto", "navigate", "visit", "back", "download", "save", "dl", "shot", "screenshot", "see", "screen")) {
            // 自动退回上一页，避免小模型卡在投稿页里反复输入/点错。
            val backSnap = runCatching { b.back() }.getOrNull()
            if (backSnap != null && !BrowserText.isUploadPage(backSnap.url)) {
                val shotBack = if (env.vision) runCatching { b.screenshot() }.getOrNull() else null
                env.context?.let { BrowserWatch.show(it, backSnap.url) }
                val backText = BrowserText.render(backSnap, page, env.outputTokens)
                return ToolResult(
                    false,
                    "Error: 刚才误点了 B站顶部「投稿」按钮进了创作中心投稿页；已自动退回上一页「${backSnap.title.ifBlank { backSnap.url }}」，本次没有输入/点击。这里不是登录页，不要让用户扫码登录。请重新 browser(action=\"read\") 看当前页面，用顶部搜索框（input:search）搜索 UP 主/视频；不要点「投稿/创作中心/会员购/下载客户端」。\n" + backText,
                    "误入投稿页，已自动返回",
                    visionImages = listOfNotNull(shotBack),
                )
            }
            return ToolResult(
                false,
                "Error: 当前浏览器停在 B站创作中心投稿页（member.bilibili.com/platform/upload），这不是看视频/点赞/评论的页面——刚才误点了顶部「投稿」按钮。不要在这里输入/点击，也不要让用户扫码登录。请立刻 browser(action=\"back\") 返回上一页，或 browser(action=\"open\", url=\"https://www.bilibili.com/\") 回到 B站首页，再 read 找搜索框搜索 UP 主；顶部「投稿/创作中心/会员购/下载客户端」都不要点。",
                "误入投稿页，请返回",
            )
        }
        if (action == "download" || action == "save" || action == "dl") {
            val url = Args.str(args, "url", "link", "href") ?: throw IllegalArgumentException("缺少参数 url")
            val target = BrowserText.normalizeUrl(url)
            if (NetGuard.obviouslyLocal(target)) return ToolResult(false, "Error: ${NetGuard.REFUSED}", NetGuard.REFUSED)
            env.context?.let { BrowserWatch.show(it, target) }
            val msg = runCatching { b.download(target) }.getOrElse { e ->
                return ToolResult(false, "Error: 下载失败（文件没有下载成功，不要告诉用户已完成）：${e.message ?: "未知错误"}", "下载失败")
            }
            return ToolResult(true, msg, "下载完成")
        }
        // 3.7.48: 视觉模型专用——只看一眼当前画面（不操作），重新拿一张带最新状态的截图。
        if (action == "shot" || action == "screenshot" || action == "see" || action == "screen") {
            if (!env.vision) return ToolResult(false, "Error: 当前模型不能看图，无法看浏览器截图；请用 read 读取页面文字（元素编号/文字）来操作", "当前模型不能看图")
            val shot = runCatching { b.screenshot() }.getOrNull()
                ?: return ToolResult(false, "Error: 浏览器截图失败（页面可能还没渲染好）；稍后再试或改用 read 看页面文字", "截图失败")
            val info = runCatching { b.shotInfo() }.getOrNull()
            return ToolResult(
                true,
                "已附上浏览器当前画面（红圈 = 上一次点击的位置；淡青网格线是 250/500/750 坐标刻度）。截图坐标用 0-1000 相对值：左上 (0,0)，右下 (1000,1000)。要点击图片/图标/任意位置：browser(action=click, x=…, y=…)。看不清的元素可先用 browser(action=read) 看元素编号。" + shotInfoBlock(info),
                "浏览器画面", visionImages = listOf(shot),
            )
        }
        var clickLabel: String? = null
        var clickXy: Pair<Float, Float>? = null
        var openedLocalPreview = false
        val snap: PageSnapshot = when (action) {
            "open", "goto", "navigate", "visit" -> {
                val url = Args.str(args, "url", "link", "href") ?: throw IllegalArgumentException("缺少参数 url")
                // 3.7.111: local HTML (file://, absolute path, or workspace-relative like index.html)
                // is served on 127.0.0.1 by LocalPreviewServer instead of being mangled into
                // https://file:///… (which used to fail with "Unable to resolve host file").
                val localTarget = try { BrowserText.localOpenUrl(url, env.sandbox.root) } catch (e: Exception) {
                    return ToolResult(false, "Error: ${e.message ?: "路径无效"}。工作区：${env.sandbox.root.path}。请用 list/read 确认真实文件后再打开，不要编造路径。", "路径无效")
                }
                val target = if (localTarget != null) {
                    runCatching { BrowserText.previewUrl(localTarget, env.sandbox.root) }.getOrElse { e ->
                        // 3.7.204：Downloads 模式（Scoped Storage/SAF）下，用户或别的 App 放进
                        // Download/IRIDIS/workspace 的文件能被 read/edit 通过 SAF 看到，但 app 的
                        // 直接 File 路径看不到它；以前这里只查 File.exists()，于是出现
                        // 「读取 index.html 成功（507 行），browser open index.html 却提示本地文件不存在」。
                        // 预览服务器只能服务真实文件：先经 SAF 读出并镜像到应用缓存目录，再打开镜像。
                        val mirrored = mirrorExternalPreview(localTarget, env)
                            ?: return ToolResult(false, "Error: ${e.message ?: "本地文件打不开"}。请先用 list/read 确认 workspace 里的真实路径（工作区：${env.sandbox.root.path}）；不要编造文件名。", "打开本地文件失败")
                        mirrored
                    }
                } else {
                    val t = BrowserText.normalizeUrl(url)
                    // local names / private IP literals are refused here without DNS; names are
                    // resolved and checked by the real browser (WebViewBrowser) before loading.
                    if (NetGuard.obviouslyLocal(t)) return ToolResult(false, "Error: ${NetGuard.REFUSED}", NetGuard.REFUSED)
                    t
                }
                openedLocalPreview = localTarget != null
                val opened = b.open(target)
                // 3.7.117: WebView error page（「网页无法打开」）must be a failed tool result, not a
                // successful open — otherwise the model sees the last screenshot / task text and claims
                // the scene rendered fine.
                if (BrowserText.isWebErrorPage(opened) || BrowserText.isSearchResidual(opened.url) && !BrowserText.isSearchResidual(target)) {
                    if (BrowserText.isWebErrorPage(opened)) {
                        val why = opened.lines.firstOrNull { it.contains("ERR_") || it.contains("网页无法打开") } ?: opened.title.ifBlank { "网页无法打开" }
                        return ToolResult(
                            false,
                            "Error: 打开 $target 失败——浏览器当前是错误页「网页无法打开」（$why），不是目标页面，没有渲染出任何场景，本次也没有附带页面截图。绝对不要根据上一张旧截图或任务描述声称页面已正常打开/画面已渲染/看到便利店场景。如果这是本地 HTML，请改用 browser(action=\"open\", url=\"文件名.html\") 重新打开（不要写死或复用旧的 127.0.0.1 端口，端口可能随应用重启失效）。",
                            "打开失败：网页无法打开",
                        )
                    }
                    val shotErr = if (env.vision) runCatching { b.screenshot() }.getOrNull() else null
                    return ToolResult(false, "Error: 打开 ${target} 失败——浏览器还停在旧的搜索页「${opened.title.ifBlank { opened.url }}」，没有进入目标网站。请检查网址是否完整（如 https://www.bilibili.com/）后再 browser(action=\"open\", url=\"...\") 试一次；不要对用户说已打开。", "打开失败（仍停在搜索页）", visionImages = listOfNotNull(shotErr))
                }
                // 3.7.194：本地页面打开后仍有脚本错误（例如 importmap 被追加到文件末尾导致
                // Failed to resolve module specifier "three"），必须返回失败步骤，不能显示「完成」让模型
                // 误以为验证通过、进而编造“渲染正常/无黑屏”。
                if (localTarget != null) {
                    val marks = listOf("[页面脚本错误]", "[脚本错误]", "Failed to resolve module specifier", "An import map is added after")
                    val errs = opened.lines.filter { l -> marks.any { l.contains(it, ignoreCase = true) } }.take(4)
                    // 3.7.210：浏览器只会在 </script> 报 SyntaxError: Unexpected end of input，本地模型不知道该修哪一行；
                    // 这里直接对本地 HTML 做结构检查，把未闭合括号的起始行号和源码行附进工具结果。
                    val structureIssue = readLocalHtmlForCheck(localTarget, env)?.let { html ->
                        runCatching { com.iris.localai.ui.markdown.ThreeAssets.structureIssue(html) }.getOrNull()
                    }
                    if (errs.isNotEmpty() || !structureIssue.isNullOrBlank()) {
                        val shotErr = if (env.vision) runCatching { b.screenshot() }.getOrNull() else null
                        val moduleErr = errs.any { it.contains("module specifier", true) || it.contains("import map", true) || it.contains("Failed to resolve", true) }
                        val syntaxEnd = errs.any { it.contains("Unexpected end of input", true) }
                        val hint = buildString {
                            if (moduleErr) {
                                append("\n【修复提示】这是 importmap/模块解析错误：importmap 必须只有一个，并且放在所有 <script type=\"module\"> 之前的 <head> 里；删除文件末尾追加的测试 importmap、TEST 调试脚本或重复的 module 脚本，把缺失的 import 放回主脚本。")
                            } else if (!structureIssue.isNullOrBlank()) {
                                append("\n【修复提示·已定位】不要从文件头逐段读到尾，也不要读 vendor/three.module.js 等库文件；上面的结构检查已经指出未闭合括号所在行：先 read(path=\"$localTarget\", offset=定位行-10, limit=30) 看那一段，再用 edit 按行补齐缺失的循环体/语句和右括号（如果是整段被截断，用 edit 把缺失的小段补回），修完立刻重新 browser open 验证；出现干净页面（无 [页面脚本错误]）前禁止说已修好/验证通过。")
                            } else if (syntaxEnd) {
                                append("\n【修复提示】报错在脚本末尾的 Unexpected end of input 通常是前面有未闭合的 { / ( / [ 或模板字符串；先用 read 查看本次最后修改过的区间（不要从文件头逐段翻），找到缺少右括号的代码块补齐，修完重新 browser open 验证。")
                            } else {
                                append("\n【修复提示】按报错行 read 附近 30 行后用 edit 最小修复，修完重新 browser open 验证；出现干净页面（无 [页面脚本错误]）前禁止说已修好/验证通过。")
                            }
                        }
                        val structPart = if (!structureIssue.isNullOrBlank()) "\n【静态结构检查·精确定位】$structureIssue" else ""
                        return ToolResult(
                            false,
                            "Error: 本地页面 $localTarget 未通过验证，本次打开不算验证通过，禁止对用户/文档说已修好、渲染正常或无黑屏：\n" +
                                (if (errs.isNotEmpty()) errs.joinToString("\n") + "\n" else "[结构检查] 页面脚本尚未通过结构检查\n") +
                                structPart + BrowserText.render(opened, page, env.outputTokens) + hint,
                            if (errs.isNotEmpty()) "页面脚本错误：验证未通过" else "结构检查未通过",
                            visionImages = listOfNotNull(shotErr),
                        )
                    }
                }
                opened
            }
            "read", "snapshot", "look", "next" -> b.snapshot()
            "press", "key", "enter", "submit" -> {
                val key = Args.str(args, "key", "text", "value")?.trim()?.takeIf { it.isNotEmpty() } ?: "Enter"
                b.press(key) ?: return ToolResult(
                    false,
                    "Error: 没有可以按键的输入框（先 browser(action=type, id=评论框编号, text=…, submit=true) 或先 click 输入框再 press(key=Enter)）。本次没有提交，不要对用户说已评论。",
                    "按键失败（没有输入框）",
                )
            }
            "scroll" -> b.scroll((Args.str(args, "direction", "dir", "text") ?: "down").trim().lowercase()) ?: b.snapshot()
            "click", "tap", "press" -> run {
                clickLabel = Args.str(args, "text", "label", "name", "title")
                val fx = Args.str(args, "x", "px", "cx")?.trim()?.toFloatOrNull()
                val fy = Args.str(args, "y", "py", "cy")?.trim()?.toFloatOrNull()
                if (fx != null && fy != null) {
                    clickXy = fx to fy
                    b.tap((fx / 1000f).coerceIn(0f, 1f), (fy / 1000f).coerceIn(0f, 1f))
                } else if (id != null) b.click(id)
                else if (!clickLabel.isNullOrBlank()) b.clickText(clickLabel!!)
                else throw IllegalArgumentException("click 需要 id（元素编号）、text（要点的文字，如 点赞）或 x+y（截图位置，0-1000 相对坐标）")
            } ?: run {
                val shot = if (env.vision) runCatching { b.screenshot() }.getOrNull() else null
                val blocked = b.lastClickBlocked()
                val what = clickXy?.let { "x=${it.first.toInt()} y=${it.second.toInt()}（0-1000 相对坐标）" }
                    ?: "id=${id ?: "-"} text=${clickLabel ?: "-"}"
                // 3.7.63: 点了链接但页面根本没跳转（必应/谷歌搜索结果的脚本拦截了 target=_blank 新窗口）。
                // 明确报错并给出 href，让模型直接 browser(action=open, url=href)，不能把“完成”当成“已打开”。
                if (blocked != null && blocked.startsWith("nav:")) {
                    val href = blocked.removePrefix("nav:")
                    return ToolResult(
                        false,
                        "Error: 点击了链接（$what）但页面没有跳转，还停在原来的页面上——这个链接被网页脚本拦截了（常见于必应/谷歌搜索结果的“在新窗口打开”），本次没有打开成功，不要对用户说已打开/已进入 B站。请立刻改用 browser(action=\"open\", url=\"$href\") 直接打开这个地址；如果用户只是让你“打开 B站/打开某网站”，直接 open 官网（B站=https://www.bilibili.com/），不要点旧搜索页里的链接。",
                        "点击后页面没跳转",
                        visionImages = listOfNotNull(shot),
                    )
                }
                if (blocked != null) {
                    val hint2 = if (env.vision) "；已附上当前画面" else ""
                    return ToolResult(
                        false,
                        "Error: 没有点击「$blocked」——页面顶部的「发送」是发弹幕的按钮，不是评论！发 B站评论最稳的做法：" +
                            "先 browser(action=read) 找到标着「←评论框」的输入框编号（如 input:rich），然后一步 browser(action=type, id=评论框编号, text=评论内容, submit=true)：" +
                            "工具会自动找评论区的「发布」按钮并点击（找不到会往下滚一屏再找、再回车），[提交结果] 会写明是否点到、输入框有没有清空；" +
                            "看最新截图确认：输入框清空且评论出现在列表里才算成功，没出现就 scroll(direction=down) 后 read 找「发布」按钮 click(id=…) 或 click(text=发布)，或按截图坐标 click(x,y) 点蓝色「发布」。$hint2。" +
                            "本次点击没有成功，不要对用户说已评论。",
                        "点到了发弹幕的按钮（已拦下）",
                        visionImages = listOfNotNull(shot),
                    )
                }
                val hint = if (clickXy != null) "（坐标点击没生效：浏览器没接住这次触摸，换个位置或先 read 看元素编号）"
                    else if (env.vision) "；已附上当前画面：看准目标改用 x,y 点击（0-1000 相对坐标），或 browser(action=read) 看最新元素编号（评论框、发布按钮等动态内容也在里面）"
                    else "；先 browser(action=read) 看页面上的元素编号或文字"
                val commentHint = if ((clickLabel ?: "").contains("发送") || (clickLabel ?: "").contains("发布"))
                    "；注意：B站评论区底部的「发布」才是评论提交按钮（页面窄时可能要先把评论区往下滚才出现，DOM 在 bili-comments 的 Shadow DOM 里），页面顶部弹幕栏的「发送」是发弹幕的不是评论；最稳的是先 type(id=「←评论框」编号, text=评论, submit=true) 让工具自动找「发布」，或截图找蓝色「发布」按钮用 click(x,y) 点。" else ""
                return ToolResult(false, "Error: 没找到要点击的元素（$what）$hint$commentHint。本次点击没有成功——不要对用户说已点赞/已评论/已完成。", "找不到元素", visionImages = listOfNotNull(shot))
            }
            "type", "fill", "input" -> {
                var text = Args.str(args, "text", "value", "content", "query") ?: throw IllegalArgumentException("缺少参数 text")
                val submit = Args.bool(args, "submit", "enter") ?: false
                val lbl = Args.str(args, "label", "name", "placeholder")?.takeIf { it.isNotBlank() }
                val auto = if (id == null && lbl == null) {
                    // 3.7.56: 小模型有时只传 text 忘了 id/label（或把 id 写丢）——自动找评论框兜底。
                    listOf("评论区", "评论", "说说你的看法", "写评论").firstNotNullOfOrNull { k -> b.findInput(k) }
                } else null
                val box = when {
                    id != null -> id
                    lbl != null -> b.findInput(lbl) ?: return ToolResult(
                        false,
                        "Error: 没找到输入框（label=$lbl）；先用 browser(action=read) 看页面里的输入框编号（input / textarea / input:rich，如评论框），再用 type(id=编号, text=…) 输入。",
                        "找不到输入框",
                    )
                    auto != null -> auto
                    else -> throw IllegalArgumentException("type 需要 id（输入框编号，纯数字如 44，不要写 [44]）或 label（输入框提示文字，如 评论）")
                }
                // 3.7.64: 小模型把用户的「评论三个狗头」擅自换成「哈哈」发出去。评论框若用户明确要求狗头，
                // 模型却写成别的词，就按用户原意改成 B站狗头表情代码 [doge]（「三个狗头」= 一条评论 [doge][doge][doge]）。
                val isCommentBox = auto != null || box == b.findInput("评论")
                val fixedComment = BrowserText.fixCommentText(env.userText, text, isCommentBox)
                if (fixedComment != text) {
                    android.util.Log.i("IrisAgent", "comment text fixed by user request: \"${text.take(60)}\" -> \"${fixedComment.take(60)}\"")
                    text = fixedComment
                }
                b.type(box, text, submit)
                    ?: return ToolResult(false, "Error: 没找到输入框 [$box]（页面可能变了）；先 browser(action=read) 重新看元素编号再输入。没有输入成功，不要对用户说已写好。", "找不到输入框 [$box]")
            }
            "back" -> b.back()
            else -> return ToolResult(false, "Error: unknown action $action (open, read, click, type, scroll, back, shot, download)", "未知操作")
        }
        // 3.7.66: 点/输入之后发现页面变成 B站投稿上传页（顶部「投稿」按钮）→ 明确报错让模型返回，不把错误页面当完成。
        if (BrowserText.isUploadPage(snap.url) && !BrowserText.wantsUpload(env.userText) && action != "back") {
            val shotUp = if (env.vision) runCatching { b.screenshot() }.getOrNull() else null
            return ToolResult(
                false,
                "Error: 点错了！浏览器进入了 B站创作中心投稿页（${snap.url.take(120)}）——刚才点到了页面顶部的「投稿」按钮（这是上传视频的，不是搜索/点赞/评论）。这里不是登录页，不要让用户扫码登录。请立刻 browser(action=\"back\") 返回上一页，或 browser(action=\"open\", url=\"https://www.bilibili.com/\") 回到 B站首页，再用顶部搜索框搜索 UP 主。",
                "点错按钮：进了投稿页",
                visionImages = listOfNotNull(shotUp),
            )
        }
        env.context?.let { BrowserWatch.show(it, snap.url) }
        val text = BrowserText.render(snap, page, env.outputTokens)
        val blankLocal = openedLocalPreview && (snap.lines.isEmpty() ||
            snap.lines.all { it.isBlank() || it.contains("(empty page)") || it.contains("(page did not answer)") || it.contains("(page could not be read)") })
        val blankNote = if (blankLocal)
            "\n\n【系统提示】这次只拿到本地页面加载中的空白快照（没有脚本错误），不代表黑屏或代码写错：不要改文件、不要加调试脚本或错误监听，先 browser(action=\"read\") 或 browser(action=\"shot\") 再确认一次；若之后出现 [画布] 且已渲染帧数 > 0 就是正常渲染。" else ""
        val pageText = text + blankNote + BrowserText.localPageHint(snap.url.orEmpty(), text)
        val dl = b.lastDownloadMessage()
        val tail = if (dl.isNullOrBlank()) "" else "\n↓ 浏览器下载结果：$dl" + if (b.lastDownloadSucceeded()) "" else "（未成功，请勿说已下载完成）"
        val subNote = b.lastSubmitNote()
        val submitTail = if (subNote.isNullOrBlank()) "" else "\n[提交结果] $subNote"
        // 3.7.98 性能：read 只返回文字快照，不再每步都编码一张截图（大模型多模态预填充是浏览器操控的主要耗时）。
        // 3.7.229 性能：识图（mmproj）本身也要逐张编码；普通文字页面上的成功点击/输入/滚动/返回
        // 只回文字快照，不再每步自动附截图；只有坐标点击、文字很少/画布/错误页、以及打开本地预览
        // （要看渲染效果）才自动截图。需要看画面时模型可随时 browser(action="shot")。
        val textOnly = action == "read" || action == "snapshot" || action == "look" || action == "next"
        val snapJoined = snap.lines.joinToString("\n")
        // 3.7.230：B站等普通网页里也有小头像/图标 canvas（如 135x135），不能一看到 [画布] 就附截图。
        // 只有文字很少（画布/矢量页面、空白页）时才按画布/空白页处理；文字很多的普通网页仍只回文字。
        val canvasOnly = snapJoined.contains("[画布]") && snapJoined.length < 600
        val sparseOrVisual = snap.lines.isEmpty() || snapJoined.length < 80 || canvasOnly ||
            snapJoined.contains("网页无法打开") || snap.title.contains("网页无法打开")
        val localPreviewOpen = action == "open" && snap.url.startsWith("http://127.0.0.1:")
        val shotWanted = env.vision && !textOnly && (clickXy != null || sparseOrVisual || localPreviewOpen)
        val shot = if (shotWanted) runCatching { b.screenshot() }.getOrNull() else null
        val shotInfo = if (shot != null) runCatching { b.shotInfo() }.getOrNull() else null
        val skippedForSpeed = env.vision && !textOnly && !shotWanted
        val visionTail = if (env.vision) {
            when {
                textOnly -> "\n【截图】read 只返回文字快照以省去图片预填充（更快）；需要看画面时调用 browser(action=\"shot\")。"
                skippedForSpeed -> "\n【截图】为省识图耗时，本次成功操作只返回文字快照（未附截图）；需要确认画面/找图标/确认是否点中时，调用 browser(action=\"shot\")。"
                shot != null -> "\n【截图】已附上浏览器当前画面（红圈 = 刚才点击处；淡青网格线是 250/500/750 坐标刻度；坐标 0-1000 相对值，左上(0,0) 右下(1000,1000)）。可 click(x=…, y=…) 点任何看到的东西；以截图为准确认有没有点中，截图没变就是没点中，换个方法重试并如实告知用户。" + shotInfoBlock(shotInfo)
                else -> "\n【截图】当前画面截取失败，以页面文字为准。"
            }
        } else ""
        // 3.7.52: 明确的登录/扫码页面——停止操控，让模型请用户扫码登录（AgentLoop 本轮随后禁用 browser）。
        val loginTail = BrowserText.loginNotice(snap).orEmpty()
        return ToolResult(true, pageText + tail + submitTail + visionTail + loginTail, if (loginTail.isNotEmpty()) "需要登录，请扫码" else snap.title.ifBlank { snap.url }.take(40), visionImages = listOfNotNull(shot))
    }
}

/** Pure helpers of the browser tool (unit-tested). */
/**
 * 3.7.204：把 SAF 外部工作区里的本地 HTML（及同目录/子目录下的小型静态资源）镜像到应用缓存，
 * 供 LocalPreviewServer 从真实文件提供预览。返回预览地址；无法读取时返回 null。
 */
private const val PREVIEW_MIRROR_MAX_FILE = 2L * 1024 * 1024
private const val PREVIEW_MIRROR_MAX_FILES = 16
private val PREVIEW_MIRROR_ASSETS = setOf(
    "html", "htm", "xhtml", "css", "js", "mjs", "json", "svg", "png", "jpg", "jpeg", "webp", "gif", "wasm", "glb", "gltf", "txt",
)

/** 3.7.210：读取本地 HTML 源码做结构诊断；SAF 外部文件经 external 读。 */
private fun readLocalHtmlForCheck(localTarget: String, env: ToolEnv): String? {
    val name = localTarget.substringBefore('?').substringBefore('#')
    if (!name.endsWith(".html", true) && !name.endsWith(".htm", true) && !name.endsWith(".xhtml", true)) return null
    val file = BrowserText.localFile(localTarget) ?: return null
    if (file.isFile && file.canRead()) return runCatching { file.readText() }.getOrNull()
    val rel = runCatching { env.sandbox.relative(file) }.getOrNull() ?: return null
    if (rel == "." || rel.startsWith("/") || rel.split('/').any { it == ".." }) return null
    return env.external?.let { ext ->
        runCatching { ext.read(rel, PREVIEW_MIRROR_MAX_FILE)?.toString(Charsets.UTF_8) }.getOrNull()
    }
}

private fun mirrorExternalPreview(localTarget: String, env: ToolEnv): String? {
    val external = env.external ?: return null
    val ctx = env.context ?: return null
    val file = BrowserText.localFile(localTarget) ?: return null
    val rel = runCatching { env.sandbox.relative(file) }.getOrNull() ?: return null
    if (rel == "." || rel.startsWith("/") || rel.split('/').any { it == ".." }) return null
    val base = File(ctx.cacheDir, "preview-saf")
    // 每次重新镜像，避免 SAF 里已删除/改名的旧资源继续从缓存命中。
    runCatching { base.deleteRecursively() }
    if (!base.mkdirs() && !base.isDirectory) return null
    var copied = 0
    fun copyOne(r: String): Boolean {
        if (copied >= PREVIEW_MIRROR_MAX_FILES) return false
        val bytes = external.read(r, PREVIEW_MIRROR_MAX_FILE) ?: return false
        val out = File(base, r)
        val parent = out.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        return runCatching { out.writeBytes(bytes); copied++; true }.getOrDefault(false)
    }
    val target = File(base, rel)
    if (!target.isFile && !copyOne(rel)) return null
    fun walk(dirRel: String, depth: Int) {
        if (depth > 2 || copied >= PREVIEW_MIRROR_MAX_FILES) return
        val entries = runCatching { external.list(dirRel) }.getOrNull() ?: return
        for (e in entries) {
            if (copied >= PREVIEW_MIRROR_MAX_FILES) break
            val child = if (dirRel == ".") e.name else "$dirRel/${e.name}"
            if (e.isDir) {
                walk(child, depth + 1)
            } else {
                val ext = e.name.substringAfterLast('.', "").lowercase()
                if (ext in PREVIEW_MIRROR_ASSETS && e.size <= PREVIEW_MIRROR_MAX_FILE) copyOne(child)
            }
        }
    }
    // 目标在根目录时从镜像根遍历；在子目录时只镜像该子目录这一层及下一层，不扫整个大工作区。
    val parentRel = rel.substringBeforeLast('/', "")
    walk(parentRel.ifEmpty { "." }, 0)
    // 目标文件刚刚已被删除/改名的极端情况
    if (!target.isFile) return null
    return runCatching { BrowserText.previewUrl(target.toURI().toString(), base) }.getOrNull()
}

object BrowserText {
    /** 3.7.52: 明确的登录/扫码页面标记——AgentLoop 看到后本轮不再让模型继续操作浏览器。 */
    const val LOGIN_MARK = "【页面需要登录】"

    // 登录页的 URL 特征：passport.bilibili.com/login、login.taobao.com、/user/login、/signin …
    // 3.7.53: 3.7.52 的 LOGIN_URL 正则少了一个右括号，安卓上 BrowserText 初始化直接抛 ExceptionInInitializerError，
    // 所有 browser 操作都报错「com.iris.localai.agent.web.BrowserText」。修好括号，并改成懒加载 + 全程兜底，任何正则问题都不能拖垮浏览器。
    private val LOGIN_URL: Regex by lazy {
        Regex(
            "(?i)(?:^https?://[^/]*(?:passport\\.|login\\.|signin\\.|sign-in\\.|accounts\\.|auth\\.|sso\\.|oauth\\.)" +
                "|/(?:login|signin|sign-in|sign_in|log-in|log_in|account/login|user/login|member/login|passport|sso)(?:[/?#.]|$))"
        )
    }
    // 页面上明确的扫码登录文案（不是页面角落的「登录」链接）
    private val QR_LOGIN: Regex by lazy {
        Regex("扫码登录|二维码登录|扫一扫登录|扫描二维码.{0,10}登录|(?:打开|使用|请用).{0,16}(?:APP|app|客户端).{0,8}扫码|二维码.{0,8}(?:已失效|过期)")
    }
    private val PW_LOGIN: Regex by lazy { Regex("密码登录|验证码登录|账号登录|用户名登录|手机号登录|短信登录|忘记密码") }
    private val OTHER_WAY: Regex by lazy { Regex("其他方式登录|其他登录方式|切换.{0,4}登录|账号密码登录|登录后(?:查看|继续|可)|请先登录") }

    /** 清晰的登录/扫码页（含登录弹窗）：URL 是登录地址，或页面有明确的扫码登录/密码登录表单。 */
    fun isLoginPage(s: PageSnapshot): Boolean = runCatching {
        val url = s.url.orEmpty()
        val title = s.title.orEmpty()
        if (LOGIN_URL.containsMatchIn(url)) return@runCatching true
        if (title.contains("登录") && (title.startsWith("登录") || title.contains("登录 -") || title.contains("登录-") || title.contains("账号登录") || title.contains("扫码"))) return@runCatching true
        val text = s.lines.joinToString("\n")
        // 有密码输入框 + 登录方式/忘记密码字样 = 密码登录表单
        if (s.lines.any { it.contains("input:password") } && PW_LOGIN.containsMatchIn(text)) return@runCatching true
        // 扫码登录：必须有「扫码/二维码登录」文案，并且有登录方式/登录表单等旁证（避免普通页面评论/标题里出现「扫码登录」就误判）
        if (QR_LOGIN.containsMatchIn(text)) {
            if (PW_LOGIN.containsMatchIn(text) || OTHER_WAY.containsMatchIn(text)) return@runCatching true
            // 内容很少的纯登录页（整页只有登录组件）
            if (s.lines.size <= 45) return@runCatching true
        }
        false
    }.getOrDefault(false)

    /** 登录页提示（非登录页返回 null）。 */
    fun loginNotice(s: PageSnapshot): String? = runCatching {
        if (!isLoginPage(s)) return@runCatching null
        val where = buildString {
            if (s.title.isNotBlank()) append("页面标题「${s.title.take(40)}」")
            if (s.url.isNotBlank()) append(if (isEmpty()) "" else "、").append("地址 ${s.url.take(120)}")
        }
        "\n\n$LOGIN_MARK 当前是明确的登录/扫码页面" + (if (where.isNotEmpty()) "（$where）" else "") + "，网页要求登录后才能继续。" +
            "不要继续点击、输入或尝试绕过登录，也不要换别的工具查；本轮 browser 到此停止。" +
            "请直接用一两句话告诉用户：当前页面需要登录，请点开「观看」（或通知里的浏览器）用手机扫码登录，登录完成后回复「继续」，然后等待用户回复。"
    }.getOrNull()

    /** 3.7.59: 小模型常把用户给的网址混在搜索短语里（如「github github.com/owner/repo」）；把里面的完整网址拆出来直接打开。 */
    private val URL_IN_TEXT: Regex by lazy {
        Regex("(?i)https?://[A-Za-z0-9\\-._~:/?#@!$&'*+,;=%]+|(?:www\\.)?(?:[a-z0-9-]+\\.)+(?:com|cn|org|net|io|dev|app|me|top|xyz|edu|gov)(?:/[A-Za-z0-9\\-._~:/?#@!$&'*+,;=%]*)?")
    }
    fun extractDirectUrl(raw: String): String? {
        val u = raw.trim()
        if (u.startsWith("http://", true) || u.startsWith("https://", true)) {
            return u.takeWhile { !it.isWhitespace() }.trimEnd('.', ',', ';', ')', '。', '，', '；')
        }
        if (u.contains('.') && !u.contains(' ')) return u
        val m = URL_IN_TEXT.find(u)?.value ?: return null
        val clean = m.trimEnd('.', ',', ';', ')', '。', '，', '；')
        return if (clean.startsWith("http", true)) clean else "https://$clean"
    }

    /** 3.7.66: B站创作中心投稿/上传视频页——不是登录页，也不是看视频/评论页。 */
    fun isUploadPage(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("member.bilibili.com/platform/upload") || (u.contains("member.bilibili.com/platform") && (u.contains("/upload") || u.contains("/submit") || u.contains("/publish")))
    }

    /** 用户本轮确实要投稿/上传视频时才允许进创作中心上传页。 */
    fun wantsUpload(userText: String): Boolean {
        val t = userText
        return t.contains("投稿") || t.contains("上传视频") || t.contains("发布视频") || t.contains("上传稿件") || t.contains("创作中心") || t.contains("up投稿")
    }

    /** 3.7.63: 页面是不是必应/谷歌的搜索结果页（web_search 残留页）。 */
    fun isSearchResidual(url: String): Boolean {
        val u = url.lowercase()
        return (u.contains("bing.com/search") || u.contains("google.com/search") || u.contains("google.com.hk/search")) && !u.contains("search.bilibili.com")
    }

    /** 3.7.64: 保住用户要发的评论内容——「评论三个狗头」必须是 [doge][doge][doge]，不能被模型改成「哈哈」。 */
    fun fixCommentText(userText: String, text: String, isCommentBox: Boolean): String {
        if (!isCommentBox) return text
        if (!userText.contains("评论")) return text
        val wantsDoge = userText.contains("狗头") || userText.contains("doge", ignoreCase = true) || userText.contains("🐶")
        if (!wantsDoge) return text
        val n = when {
            Regex("(三个|三条|三只|三次|3个|3条|3只|3次)").containsMatchIn(userText) -> 3
            Regex("(两个|两条|两只|两次|2个|2条|2只|2次)").containsMatchIn(userText) -> 2
            else -> 1
        }
        val doge = Regex("\\[doge\\]", RegexOption.IGNORE_CASE)
        var t = text.trim()
        if (!doge.containsMatchIn(t)) {
            t = t.replace("狗头", "[doge]").replace("🐶", "[doge]")
            if (!doge.containsMatchIn(t)) t = "[doge]".repeat(n)
        }
        val cnt = doge.findAll(t).count()
        if (cnt in 1 until n && doge.replace(t, "").isBlank()) t = "[doge]".repeat(n)
        return t
    }

    /** 3.7.111: file:// / file:/ URL (or a file path encoded as one) → local [File], else null. */
    fun localFile(url: String): File? {
        val u = url.trim().trim('"', '\'', '`')
        if (!u.startsWith("file:", true)) return null
        val clean = u.substringBefore('#').substringBefore('?')
        val rawPath = runCatching { java.net.URI(clean).path }.getOrNull()
            ?: clean.removePrefix("file://").removePrefix("file:/")
        val path = runCatching { java.net.URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8") }.getOrDefault(rawPath)
        if (path.isBlank()) return null
        return File(path)
    }

    /** 3.7.117: did WebView land on its own error page（「网页无法打开」/ chrome-error）? */
    fun isWebErrorPage(s: PageSnapshot): Boolean {
        val title = s.title.trim()
        val url = s.url.trim()
        val text = s.lines.joinToString("\n")
        return url.startsWith("chrome-error://", true) ||
            title == "网页无法打开" || title.equals("Webpage not available", true) ||
            text.contains("[网页无法打开]")
    }

    /** 3.7.111: does [raw] name a local HTML file rather than a website / search query? */
    fun isLocalHtmlReference(raw: String): Boolean {
        val u = raw.trim().trim('"', '\'', '`')
        if (u.isEmpty() || u.any { it.isWhitespace() } || u.contains("://")) return false
        if (u.startsWith("http:", true) || u.startsWith("https:", true)) return false
        val p = u.substringBefore('?').substringBefore('#').lowercase()
        return p.endsWith(".html") || p.endsWith(".htm") || p.endsWith(".xhtml") ||
            p.startsWith("./") || p.startsWith("../") || p.startsWith("/")
    }

    /**
     * 3.7.111: turn a local HTML reference into a `file:` URL (absolute paths, `file://…`, or a
     * workspace-relative name like `index.html` / `game/index.html`). Returns null for normal web URLs.
     */
    fun localOpenUrl(raw: String, workspaceRoot: File): String? {
        val u = raw.trim().trim('"', '\'', '`')
        if (u.startsWith("file:", true)) return u
        // 3.7.117: if the model/user opens a stale http://127.0.0.1:<port>/page.html preview URL
        // (the port used to change after every app restart →「网页无法打开」), map it back to the
        // real workspace file and let previewUrl rebuild the current preview URL.
        if (u.startsWith("http://127.0.0.1", true) || u.startsWith("http://localhost", true)) {
            val uri = runCatching { java.net.URI(u) }.getOrNull()
            val host = uri?.host?.lowercase()
            if (host == "127.0.0.1" || host == "localhost") {
                val rel = (uri?.path ?: "").trimStart('/')
                if (rel.endsWith(".html", true) || rel.endsWith(".htm", true)) {
                    val f = File(workspaceRoot, rel)
                    val root = workspaceRoot.canonicalFile
                    val canon = runCatching { f.canonicalFile }.getOrNull()
                    if (canon != null && canon.isFile && canon.path.startsWith(root.path + File.separator)) {
                        return canon.toURI().toString() + buildString {
                            val q = u.substringBefore('#').let { if ('?' in it) it.substringAfter('?') else "" }
                            if (q.isNotEmpty()) append('?').append(q)
                            if ('#' in u) append('#').append(u.substringAfter('#'))
                        }
                    }
                }
            }
        }
        val suffix = buildString {
            val q = u.substringBefore('#').let { if ('?' in it) it.substringAfter('?') else "" }
            if (q.isNotEmpty()) append('?').append(q)
            if ('#' in u) append('#').append(u.substringAfter('#'))
        }
        if (isLocalHtmlReference(u) || u.startsWith("/")) {
            val p = u.substringBefore('?').substringBefore('#')
            val f = if (p.startsWith("/")) File(p) else File(workspaceRoot, p)
            val canon = runCatching { f.canonicalFile }.getOrNull() ?: throw IllegalArgumentException("无效路径：$u")
            if (!p.startsWith("/")) {
                val root = workspaceRoot.canonicalFile
                if (canon != root && !canon.path.startsWith(root.path + File.separator)) {
                    throw IllegalArgumentException("只能打开工作区内的相对路径：$u")
                }
            }
            return canon.toURI().toString() + suffix
        }
        return null
    }

    /**
     * 3.7.111: rewrite a local `file:` URL to the loopback preview server; non-file URLs pass through.
     * Throws IllegalArgumentException with a clear Chinese reason when the file is missing/unreadable.
     */
    fun previewUrl(url: String, preferRoot: File? = null): String {
        val f = localFile(url) ?: return url
        if (!f.exists() || !f.isFile) throw IllegalArgumentException("本地文件不存在：${f.path}")
        if (!f.canRead()) throw IllegalArgumentException("本地文件不可读：${f.path}")
        val suffix = buildString {
            val q = url.substringBefore('#').let { if ('?' in it) it.substringAfter('?') else "" }
            if (q.isNotEmpty()) append('?').append(q)
            if ('#' in url) append('#').append(url.substringAfter('#'))
        }
        return LocalPreviewServer.urlFor(f, preferRoot) + suffix
    }

    fun normalizeUrl(raw: String): String {
        val u = raw.trim()
        // 3.7.63: 小模型常写「B站 / bilibili / 哔哩哔哩」当网址；以前会落到必应搜索，现在直接打开官网。
        val alias = u.lowercase().trim().trimEnd('/')
        if (alias in setOf("b站", "b站首页", "b站官网", "哔哩哔哩", "哔哩哔哩首页", "bilibili", "bilibili首页", "bilibili.com", "www.bilibili.com", "https://bilibili.com", "https://www.bilibili.com", "http://bilibili.com", "http://www.bilibili.com")) {
            return "https://www.bilibili.com/"
        }
        return when {
            u.startsWith("http://", true) || u.startsWith("https://", true) -> u.takeWhile { !it.isWhitespace() }
            u.startsWith("file:", true) -> u.takeWhile { !it.isWhitespace() }
            u.startsWith("/") -> runCatching { File(u.substringBefore('?').substringBefore('#')).toURI().toString() }.getOrDefault(u)
            u.contains('.') && !u.contains(' ') && !isLocalHtmlReference(u) -> "https://$u"
            else -> extractDirectUrl(u)
                ?: ("https://www.bing.com/search?q=" + java.net.URLEncoder.encode(u, "UTF-8"))
        }
    }

    /** 3.7.129：本地 HTML 预览验证未通过时的定向提示（让进度验证和模型都知道「还没修好」）。 */
    fun localPageHint(url: String, text: String): String {
        if (!url.contains("127.0.0.1")) return ""
        val hasErr = text.contains("[页面脚本错误]") || text.contains("[脚本错误]") || text.contains("网页无法打开")
        if (!hasErr) return ""
        val tokenLt = text.contains("Unexpected token '<'") || text.contains("Unexpected token <")
        val dupDoc = text.contains("<!DOCTYPE html>", ignoreCase = true) || Regex("<{1,2}script").containsMatchIn(text)
        val moduleErr = text.contains("Failed to resolve module specifier", true) ||
            text.contains("An import map is added after", true) || text.contains("importmap", true)
        return when {
            moduleErr ->
                "\n\n【系统提示·验证未通过】本地页面出现模块/importmap 解析错误（如 Failed to resolve module specifier \"three\"）：importmap 必须只有一个，并且位于所有 <script type=\"module\"> 之前的 <head> 内；把追加在文件末尾的测试 importmap / TEST module 脚本删掉，把 importmap 移到主脚本之前，再 browser 重开验证。"
            tokenLt && dupDoc ->
                "\n\n【系统提示·验证未通过】本地页面仍有脚本错误，而且源码里出现脚本内部又有 <!DOCTYPE html> 或重复的 <script>/import：这是 HTML 被重复粘贴/拼接的结构损坏，不是缺少常量。不要再往脚本里加 const/几何体；先用 read(offset=起始行-5, limit=30) 看重复段的起始与结束边界（找重复的 </html> 后面接回原代码的位置），再用 edit(path=\"该文件\", fromLine=起始行, toLine=结束行, new=\"\") 按行号删掉重复的那一整段（不需要抄 old），只保留文件开头一个 <!DOCTYPE html> 和原有的一组 import，然后 browser 重开验证直到不再出现 [页面脚本错误]。"
            else ->
                "\n\n【系统提示·验证未通过】本地页面仍有脚本错误（见上方 [页面脚本错误] 与 >> 报错行）；修掉报错行后再用 browser 重开验证，出现干净页面（无 [页面脚本错误]）之前不要结束或说已修好。"
        }
    }

    /** Splits the page into parts of about [tokens] and renders part [page] with a header. */
    fun render(s: PageSnapshot, page: Int, tokens: Int): String {
        val budget = (tokens - 60).coerceAtLeast(120)
        val parts = mutableListOf<StringBuilder>()
        var cur = StringBuilder()
        for (line in s.lines) {
            val l = if (line.length > 400) line.take(400) + "…" else line
            if (cur.isNotEmpty() && TokenEstimator.estimate(cur.toString() + l) > budget) {
                parts += cur; cur = StringBuilder()
            }
            cur.append(l).append('\n')
        }
        if (cur.isNotEmpty() || parts.isEmpty()) parts += cur
        val p = page.coerceIn(1, parts.size)
        return buildString {
            append("[").append(s.title.ifBlank { "(no title)" }).append(" — ").append(s.url).append("]")
            if (parts.size > 1) append(" part $p/${parts.size}")
            append('\n')
            // 3.7.61: 页面很长被分页时，把 Releases / .apk / 下载链接提到最前面，小模型不会翻页也能看到并直接点编号。
            val keyLinks = s.lines.filter { l ->
                l.contains("[APK下载链接") ||
                    (l.contains("link \"") && Regex("(?i)(releases?|\\.apk|下载\\s*apk|download|latest\\b)").containsMatchIn(l))
            }.distinct().take(10)
            if (keyLinks.isNotEmpty()) append("【重点链接】").append(keyLinks.joinToString(" | ") { it.take(110) }).append('\n')
            // 3.7.98 性能：输入框 / 评论框置顶，收紧快照预算后模型也不用翻页就能找到它们。
            val fields = s.lines.filter { l ->
                (l.contains("input:") || l.contains("textarea ") || l.contains("←评论框")) && !l.contains("←弹幕框")
            }.distinct().take(8)
            if (fields.isNotEmpty()) append("【输入框】").append(fields.joinToString(" | ") { it.take(160) }).append('\n')
            append(parts[p - 1].toString().trimEnd().ifEmpty { "(empty page)" })
            if (p < parts.size) append("\n…more: browser(action: read, page: ${p + 1})")
        }
    }
}
