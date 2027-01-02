package com.iris.localai.agent.web

import com.iris.localai.agent.core.*
import org.json.JSONObject
import org.json.JSONArray
import com.iris.localai.agent.tools.*
import com.iris.localai.agent.workspace.*
import com.iris.localai.ui.markdown.ThreeAssets
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.MotionEvent
import android.os.Environment
import android.net.Uri
import androidx.core.content.FileProvider
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.io.File

/**
 * the agent's browser — one WebView kept for the app's lifetime (so cookies and logins
 * stay), created on the main thread on first use. Off screen it is laid out at a phone size; the
 * 浏览器 page shows the same WebView so the user can watch it or sign in by hand.
 * Every call blocks the calling (tool) thread, never the main thread.
 */
class WebViewBrowser(context: Context) : BrowserDriver, SearchBrowser {
    private val ctx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var view: WebView? = null
    /** 3.7.222：优先用 Activity Context 创建 WebView（application Context 在部分机型上 WebGL 不合成画面）。 */
    @Volatile private var hostContext: Context? = null
    /** 3.7.222：本地预览页若是在离屏（未挂窗口）时加载的，挂回内置浏览器时需要重载，让 WebGL 在真实窗口里重建。 */
    @Volatile private var loadedWhileDetached = false
    @Volatile private var loading = false
    @Volatile private var navigated = 0L
    /** 3.7.40: 供百度识图页面的 input[type=file] 取图（onShowFileChooser 回调）。 */
    @Volatile private var pendingUploadPath: String? = null
    /** 3.7.43: 最近一次浏览器下载的文件名（Download/IRIDIS/downloads）。 */
    @Volatile private var lastDownload: String? = null
    /** 3.7.44: 最近一次下载的真实结果（成功带大小 / 失败带原因），给工具结果用。 */
    @Volatile private var lastDownloadMsg: String? = null
    @Volatile private var lastDownloadOk: Boolean = false
    @Volatile private var uploadPicked = false
    /** 3.7.48: 最近一次点击在画面里的相对位置（0..1）——截给视觉模型看时画红圈；只对紧跟的下一张截图有效。 */
    @Volatile private var lastTap: Pair<Float, Float>? = null
    @Volatile private var shotSeq = 0
    /** 3.7.233：最近一次截图的像素尺寸（缩放后 JPEG），写进 shot 返回的文字画面信息里。 */
    @Volatile private var lastShotDims = ""
    /** 3.7.54: 上一次 clickText 是否因为点到「发弹幕的发送按钮」而被拦下（给浏览器工具报准确的原因）。 */
    @Volatile private var clickBlocked: String? = null
    /** 3.7.57: 最近一次提交评论（type submit=true / press Enter）的真实结果说明，只对当次工具调用有效。 */
    @Volatile private var submitNote: String? = null
    /** 3.7.116: recent JS console errors for the current page (shown in snapshots so the agent can fix them). */
    private val pageErrors = java.util.Collections.synchronizedList(ArrayList<String>())
    /** 3.7.117: main-frame load failure (ERR_CONNECTION_REFUSED etc.), surfaced as 「网页无法打开」. */
    @Volatile private var mainFrameError: String? = null
    /** 3.7.185：低内存时释放隐藏的本地预览 WebView 后，下次需要浏览器时自动重新加载的地址。 */
    @Volatile private var restoreUrl: String? = null

    /**
     * the `browser` tool and 浏览器搜索 share this one WebView, so every call holds this lock
     * (reentrant; a search holds it for its whole load → consent → read sequence).
     */
    private val gate = java.util.concurrent.locks.ReentrantLock(true)

    private fun <T> exclusive(block: () -> T): T {
        if (!gate.tryLock(BUSY_WAIT_S, TimeUnit.SECONDS)) throw IllegalStateException("浏览器正忙，请稍后再试")
        submitNote = null
        try { return block() } finally { gate.unlock() }
    }

    data class Status(val url: String = "", val title: String = "", val loading: Boolean = false)
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** The WebView, created on first use. Main thread only. */
    @SuppressLint("SetJavaScriptEnabled")
    fun webView(): WebView {
        check(Looper.myLooper() == Looper.getMainLooper())
        view?.let { return it }
        val w = WebView(hostContext ?: ctx)
        runCatching { w.setLayerType(View.LAYER_TYPE_HARDWARE, null) }
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.databaseEnabled = true
        // 3.7.45: 默认电脑版浏览器——先设桌面 UA，再开宽视口 + 整页缩放，网站直接给桌面布局；
        // 页面若强制走手机版（没有 viewport 或宽高比异常），在 onPageFinished 里补一个桌面 viewport。
        w.settings.userAgentString = UA_DESKTOP
        w.settings.loadWithOverviewMode = true
        w.settings.useWideViewPort = true
        w.settings.setSupportMultipleWindows(false)
        CookieManager.getInstance().setAcceptCookie(true)
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                loading = true; navigated = System.currentTimeMillis()
                synchronized(pageErrors) { pageErrors.clear() }
                _status.value = Status(url, v.title.orEmpty(), true)
            }
            override fun onPageFinished(v: WebView, url: String) {
                loading = false
                val err = mainFrameError
                _status.value = Status(url, if (err != null) "网页无法打开" else v.title.orEmpty(), false)
                // 3.7.45: 外部网站桌面模式兜底——页面没写 viewport（或写死手机宽度）时，补成 1280 宽的桌面视口。
                // 3.7.197：本地预览页不能走这里！强制 width=1280 会让挂到 210dp 小窗后 innerWidth 仍是 1280，
                // resize 无法重算 Three.js canvas，只能看到页面左上角深蓝天空；本地预览由服务器注入 device-width。
                if (!LocalPreviewServer.isLocalPreviewUrl(url)) runCatching {
                    v.evaluateJavascript(
                        "(function(){try{if(!document.querySelector('meta[name=viewport]')){var m=document.createElement('meta');m.name='viewport';m.content='width=1280';document.head&&document.head.appendChild(m);}else{var w=Math.max(1280,window.screen&&window.screen.width||0);if(window.innerWidth<900&&w>0){document.querySelector('meta[name=viewport]').content='width=1280';}}}catch(e){}})()",
                        null,
                    )
                }
            }
            override fun onReceivedError(v: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    mainFrameError = listOfNotNull(error?.errorCode?.toString(), error?.description?.toString()).joinToString(" ")
                    _status.value = _status.value.copy(loading = false, title = "网页无法打开")
                }
            }
            override fun onReceivedHttpError(v: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                    mainFrameError = "HTTP ${errorResponse?.statusCode}"
                    _status.value = _status.value.copy(loading = false, title = "网页无法打开")
                }
            }
            // navigations (links, redirects, form posts) to a local name / private IP literal
            // are dropped. Main thread: pure check only, no DNS.
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean =
                BrowserNet.obviouslyLocal(request.url?.toString())
            // every http(s) request the page makes is checked without DNS (private literals,
            // local names); main-frame loads are also resolved and refused when the name points
            // inside. Runs on a WebView worker thread, so the lookup does not block the UI.
            override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url ?: return null
                val scheme = u.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") return null
                // 3.7.119: 内置 Three.js（含本地预览页 import map 的 https://iridis.local/three/… 和 CDN 地址）
                val three = ThreeAssets.assetFor(u.toString())
                if (three != null) {
                    return runCatching {
                        WebResourceResponse(
                            ThreeAssets.MIME, "utf-8", 200, "OK", ThreeAssets.HEADERS,
                            ThreeAssets.open(three) { ctx.assets.open(it) },
                        )
                    }.getOrNull()
                }
                val refuse = BrowserNet.obviouslyLocal(u.toString()) || (request.isForMainFrame && !BrowserNet.resolvesPublic(u.host))
                return if (refuse) BrowserNet.refusal() else null
            }
        }
        // 3.7.44: 页面里点到的下载链接用 [IrisDownloads] 在后台线程下载（带进度、校验大小、真实结果）。
        w.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val pref = runCatching { android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
            Thread {
                runCatching { startDownload(url, userAgent, pref) }
            }.start()
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                if (msg != null && msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val src = msg.sourceId().orEmpty().substringAfterLast('/')
                    val line = msg.message().orEmpty().trim().take(500) + if (src.isNotEmpty()) " ($src:${msg.lineNumber()})" else ""
                    if (line.isNotBlank()) synchronized(pageErrors) {
                        if (pageErrors.size < 12 && pageErrors.none { it == line }) pageErrors.add(line)
                    }
                }
                return false
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                val p = pendingUploadPath
                if (p == null || filePathCallback == null) {
                    runCatching { filePathCallback?.onReceiveValue(null) }
                    return false
                }
                pendingUploadPath = null
                uploadPicked = true
                return runCatching {
                    val f = File(p)
                    val uri = runCatching { FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f) }.getOrElse { Uri.fromFile(f) }
                    filePathCallback.onReceiveValue(arrayOf(uri))
                    true
                }.getOrDefault(false)
            }
        }
        layoutOffscreen(w)
        view = w
        // 3.7.185：若上次为给模型预填充腾内存销毁了本地预览，下次创建 WebView 时自动恢复原页面。
        restoreUrl?.let { u ->
            restoreUrl = null
            mainFrameError = null
            loading = true
            loadedWhileDetached = LocalPreviewServer.isLocalPreviewUrl(u)
            runCatching { w.loadUrl(u) }
        }
        return w
    }

    /** 3.7.222：由内置浏览器页面（全屏或小窗）在挂载 WebView 时调用。 */
    fun attachHost(activity: android.app.Activity) {
        hostContext = activity
    }

    /**
     * 3.7.222：内置浏览器全屏/小窗挂上 WebView 时调用。离屏加载的本地预览页在挂回真实窗口后重载一次，
     * 避免 WebGL 上下文是在没有窗口/未硬件加速时创建的，挂回来仍是纯背景色；普通网页不重载，保留状态。
     */
    fun onBrowserShown(w: WebView) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { onBrowserShown(w) }; return }
        runCatching { w.onResume() }
        w.postDelayed({
            runCatching {
                if (w.isAttachedToWindow && loadedWhileDetached && LocalPreviewServer.isLocalPreviewUrl(_status.value.url)) {
                    loadedWhileDetached = false
                    w.reload()
                }
                w.requestLayout()
                w.invalidate()
            }
        }, 350)
    }

    /** Gives a detached WebView a phone-sized layout so pages render and JS sees a viewport. */
    fun layoutOffscreen(w: WebView) {
        if (w.parent != null) return
        val dm = ctx.resources.displayMetrics
        val wSpec = View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY)
        w.measure(wSpec, hSpec)
        w.layout(0, 0, dm.widthPixels, dm.heightPixels)
        refitWebView(w)
    }

    /**
     * 3.7.196：WebView 先在离屏按整屏尺寸布局，再挂进悬浮小窗/全屏浏览器页；Three.js 页面只在
     * load 时按旧视口 setSize，切换窗口后 canvas 仍是整屏尺寸，小窗里只露出左上角深色背景。
     * 挂载/尺寸变化/离屏布局后主动派发 resize，让页面的 resize 处理重新 setSize 和更新相机。
     */
    fun refitWebView(w: WebView = webView()) {
        val js = "(function(){try{window.dispatchEvent(new Event('resize'));}catch(e){}})()"
        for (delay in longArrayOf(80L, 360L, 900L)) {
            w.postDelayed({ runCatching { w.evaluateJavascript(js, null) } }, delay)
        }
    }

    // 3.7.183：页面主线程可能被 Three.js 首次 Shader 编译占用十几秒；超时从 10s 放宽到 25s，但保留超时避免卡死。
    private fun <T> onMain(timeoutMs: Long = 25_000, block: (WebView, (T) -> Unit) -> Unit): T? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "browser called on the main thread" }
        val latch = CountDownLatch(1)
        val ref = AtomicReference<T?>(null)
        main.post {
            runCatching { block(webView()) { v -> ref.set(v); latch.countDown() } }.onFailure { latch.countDown() }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ref.get()
    }

    private fun js(script: String, timeoutMs: Long = 25_000): String? = onMain<String>(timeoutMs) { w, done ->
        w.evaluateJavascript(script) { r -> done(r ?: "null") }
    }

    /** evaluateJavascript 对字符串返回值会再 JSON 编码一层（带引号和转义），这里还原成真实字符串。 */
    private fun jsString(raw: String?): String {
        val r = raw?.trim().orEmpty()
        if (r.isEmpty() || r == "null") return ""
        return runCatching { org.json.JSONTokener(r).nextValue().let { if (it is String) it else r } }.getOrDefault(r)
    }

    /** Waits for a navigation started after [since] to finish (or a short settle when none starts). */
    // 3.7.183：Three.js 首次编译 Shader / 首帧渲染较慢，加载稳定等待 20s→30s（仍有超时上限）。
    private fun settle(since: Long, maxMs: Long = 30_000) {
        val end = System.currentTimeMillis() + maxMs
        pause(400)
        while (System.currentTimeMillis() < end) {
            val now = System.currentTimeMillis()
            if (!loading) {
                // 3.7.221：上一次页面的 onPageFinished 可能在新 loadUrl 后、新 onPageStarted 前到达并把 loading 置回 false，
                // 直接 break 会抓到旧的 about:blank/空页。没有观察到新导航时多等 1.5s 给 onPageStarted 留出时间。
                if (navigated >= since) break
                if (now - since > 1500) break
            }
            pause(150)
        }
        pause(500) // let scripts render
    }

    /** Loads [url] (public hosts only) and waits for it to settle. Caller holds [gate]. */
    private fun navigate(url: String) {
        // 3.7.111: file:// pages go through the loopback preview server so relative JS/CSS/ES
        // modules/fetch work (file:// origin blocks them). Preview URL is 127.0.0.1, allowed by NetGuard.allowLocal.
        // 3.7.117: a stale 127.0.0.1:42349 local HTML URL (browser page reload after app restart)
        // maps back to the workspace file and reopens on the current preview server.
        restoreUrl = null
        var target = if (url.startsWith("file:", ignoreCase = true)) BrowserText.previewUrl(url) else url
        if (target.startsWith("http://127.0.0.1:42349/", true) || target.startsWith("http://localhost:42349/", true)) {
            val u = runCatching { java.net.URI(target) }.getOrNull()
            val rel = u?.path.orEmpty().trimStart('/')
            if (rel.endsWith(".html", true) || rel.endsWith(".htm", true)) {
                // 3.7.200：旧地址重映射必须优先用当前智能体工作区（应用私有目录 / 自定义文件夹也适用），
                // 不能一律映射到 Download/IRIDIS/workspace —— 否则同名 index.html 会打开旧工作区里的旧文件，
                // 看起来就像「内置浏览器打不开当前页面，外部浏览器却正常」。
                val current = runCatching { (ctx as? com.iris.localai.IrisApp)?.container?.agent?.workspace?.value?.root }.getOrNull()
                val legacy = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "IRIDIS/workspace")
                val candidates = listOfNotNull(current, legacy).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                for (ws in candidates) {
                    val f = File(ws, rel)
                    if (f.isFile) {
                        runCatching { BrowserText.previewUrl(f.toURI().toString(), ws) }.getOrNull()?.let { target = it; break }
                    }
                }
            }
        }
        // resolved here (tool thread) so the agent gets a clear refusal (SecurityException).
        val uri = runCatching { java.net.URI(target) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            NetGuard.resolvePublic(uri?.host ?: runCatching { java.net.URL(target).host }.getOrNull())
        }
        val t = System.currentTimeMillis()
        mainFrameError = null
        loading = true
        val wasAttached = AtomicReference(false)
        onMain<Unit> { w, done -> wasAttached.set(w.isAttachedToWindow); w.loadUrl(target); done(Unit) }
        loadedWhileDetached = !wasAttached.get() && LocalPreviewServer.isLocalPreviewUrl(target)
        settle(t - 1)
    }

    override fun currentUrl(): String = status.value.url

    override fun open(url: String): PageSnapshot = exclusive {
        lastTap = null
        navigate(url)
        var snap = readSnapshot()
        val local = LocalPreviewServer.isLocalPreviewUrl(url) || LocalPreviewServer.isLocalPreviewUrl(snap.url) ||
            LocalPreviewServer.isLocalPreviewUrl(status.value.url)
        if (local) {
            // 3.7.242：本地预览用 WebView 的真实文档状态等待「导航完成 + 目标 URL + 画布首帧」，
            // 不再把旧 about:blank / 重载中的空文档当成 (no title)/(empty page) 返回给模型。
            // 之前 open 先返回空快照、随后截图却又显示画布已渲染 N 帧，模型因此误判黑屏并反复改代码/重开。
            val expectedUrl = if (LocalPreviewServer.isLocalPreviewUrl(url)) url else snap.url.ifBlank { status.value.url }
            awaitLocalPreviewLoaded(expectedUrl, 25_000)
            snap = readSnapshot()
            val verifyEnd = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < verifyEnd) {
                val st = docState()
                val hasCanvasState = st != null && matchesPreviewPath(st, previewPath(expectedUrl)) && st.canvases > 0
                val emptySnap = snap.title.isBlank() && snap.lines.all { it.isBlank() || it.contains("(empty page)") || it.contains("(page did not answer)") || it.contains("(page could not be read)") }
                val missingCanvas = hasCanvasState && snap.lines.none { it.contains("[画布]") }
                if (!emptySnap && !missingCanvas) break
                pause(220)
                snap = readSnapshot()
            }
            if (snap.lines.any { it.contains("[画布]") }) {
                waitPreviewFrames(7000)
                val fresh = readSnapshot()
                if (fresh.title.isNotBlank() || fresh.lines.isNotEmpty()) snap = fresh
            }
        } else {
            // 刚 loadUrl 完偶尔抓到旧 about:blank（标题空/empty page），稍等重读，避免模型误判成打不开。
            val retryEnd = System.currentTimeMillis() + 15000
            while (System.currentTimeMillis() < retryEnd && snap.title.isBlank() &&
                (snap.lines.isEmpty() || snap.lines.any { it.contains("(empty page)") || it.contains("(page did not answer)") })) {
                pause(220)
                snap = readSnapshot()
            }
            // 本地 Three.js 预览先等首帧真的画出来（离屏 rAF 暂停由 RAF_FALLBACK_HOOK 兜底），再返回快照/截图。
            val u = snap.url.ifBlank { status.value.url }
            if (LocalPreviewServer.isLocalPreviewUrl(u) && snap.lines.any { it.contains("[画布]") }) {
                waitPreviewFrames(7000)
                val fresh = readSnapshot()
                if (fresh.title.isNotBlank() || fresh.lines.isNotEmpty()) snap = fresh
            }
        }
        snap
    }

    /** 当前 WebView 文档状态，用于等待本地预览真正加载/首帧完成（3.7.242）。 */
    private data class DocState(
        val href: String = "", val ready: String = "", val canvases: Int = 0, val visible: Int = 0,
        val frames: Int = -1, val rafUsed: Boolean = false, val errors: Int = 0, val errBox: Boolean = false,
        val bodyChars: Int = 0, val path: String = "",
    )

    private fun previewPath(u: String): String =
        runCatching { java.net.URI(u.trim()).rawPath }.getOrNull()?.ifEmpty { "/" }.orEmpty()

    private fun matchesPreviewPath(st: DocState, expectedPath: String): Boolean =
        expectedPath.isEmpty() || expectedPath == "/" || st.path == expectedPath

    private fun docState(): DocState? {
        val raw = js(
            "(function(){try{var cs=document.querySelectorAll('canvas'),n=0,v=0;" +
                "for(var i=0;i<cs.length;i++){var c=cs[i];if(c.id==='__iris_mirror')continue;n++;var r=c.getBoundingClientRect?c.getBoundingClientRect():null;if(r&&r.width>1&&r.height>1)v++;}" +
                "var er=(window.__irisJsErrors&&window.__irisJsErrors.length)||0;" +
                "var eb=document.getElementById('__iris_err_box')?1:0;" +
                "var body=((document.body&&(document.body.innerText||document.body.textContent))||'').replace(/\\s+/g,'').length;" +
                "return [location.href||'',document.readyState||'',n,v,(typeof window.__irisFrames==='number')?Math.round(window.__irisFrames):-1," +
                "window.__irisRafUsed?1:0,er,eb,body,location.pathname||''].join('|');}catch(e){return '';}})()",
            4000,
        )
        val p = jsString(raw).trim().split('|')
        if (p.size < 10) return null
        return DocState(
            href = p[0], ready = p[1],
            canvases = p[2].toIntOrNull() ?: 0, visible = p[3].toIntOrNull() ?: 0,
            frames = p[4].toIntOrNull() ?: -1, rafUsed = p[5] == "1",
            errors = p[6].toIntOrNull() ?: 0, errBox = p[7] == "1",
            bodyChars = p[8].toIntOrNull() ?: 0, path = p[9],
        )
    }

    /**
     * 3.7.242：等待本地预览文档真正落到目标 URL 并完成加载 / 首帧渲染。
     * 旧实现只判断 readyState + 有无 canvas：导航还没提交时旧 about:blank 已经是 complete/no-canvas，
     * 于是立即返回空白快照，随后截图又等到新页面出画面，造成「文字说空页/无画布、画面信息却有画布 N 帧」。
     */
    private fun awaitLocalPreviewLoaded(expectedUrl: String, maxMs: Long) {
        val expectedPath = previewPath(expectedUrl)
        val end = System.currentTimeMillis() + maxMs
        var completeSince = 0L
        var lastKey = ""
        var stable = 0
        while (System.currentTimeMillis() < end) {
            val st = docState()
            if (st != null && matchesPreviewPath(st, expectedPath)) {
                // 页面已经加载完且报错：不再等首帧，让 readSnapshot 带回 [页面脚本错误]。
                if (st.ready == "complete" && (st.errors > 0 || st.errBox)) return
                if (st.ready == "complete") {
                    if (completeSince == 0L) completeSince = System.currentTimeMillis()
                    val canvasReady = st.visible > 0 && (!st.rafUsed || st.frames > 0)
                    val textReady = st.canvases == 0 && st.bodyChars > 0
                    val blankSettled = st.canvases == 0 && System.currentTimeMillis() - completeSince >= 1200
                    if (canvasReady || textReady || blankSettled) {
                        val key = "${st.path}|${st.ready}|${st.canvases}|${if (canvasReady) 1 else 0}"
                        if (key == lastKey) stable++ else { lastKey = key; stable = 0 }
                        // 连续两次状态一致再返回，避免刚好撞上 reload 刚启动的瞬间。
                        if (stable >= 1) return
                    }
                } else {
                    completeSince = 0L; lastKey = ""; stable = 0
                }
            } else {
                completeSince = 0L; lastKey = ""; stable = 0
            }
            pause(220)
        }
    }

    /** 3.7.221/3.7.242：截图前确认本地页已加载完且 canvas 至少画出一帧，避免在 reload 途中拍到空白背景。 */
    private fun waitPreviewReady(maxMs: Long) {
        awaitLocalPreviewLoaded(status.value.url, maxMs)
    }

    /** 3.7.221：等待本地预览页的 rAF 至少执行一帧（RAF_FALLBACK_HOOK 会把帧数记在 window.__irisFrames）。 */
    private fun waitPreviewFrames(maxMs: Long) {
        val end = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < end) {
            val raw = js(
                "(function(){try{if(!window.__irisRafUsed)return 'none';" +
                    "return 'n'+(window.__irisFrames||0);}catch(e){return 'none';}})()",
                2000,
            )
            val st = jsString(raw).trim()
            if (st == "none") break
            if ((st.removePrefix("n").toIntOrNull() ?: 0) > 0) break
            pause(150)
        }
    }

    /** Reads title/url/text of the page. Caller holds [gate]. */
    private fun readSnapshot(): PageSnapshot {
        waitLazy()
        val raw = js(BrowserScripts.SNAPSHOT) ?: return PageSnapshot("", status.value.url, listOf("(page did not answer)"))
        val snap = BrowserScripts.parseSnapshot(raw) ?: return PageSnapshot("", status.value.url, listOf("(page could not be read)"))
        val have = snap.lines.joinToString("\n")
        val extra = synchronized(pageErrors) { pageErrors.toList() }
            .filter { e -> val key = e.take(80); key.isNotBlank() && !have.contains(key) }
            .map { "[脚本错误] $it" }
        val err = mainFrameError
        val lines = if (err != null && snap.lines.none { it.startsWith("[网页无法打开]") }) snap.lines + "[网页无法打开] $err" else snap.lines
        val title = if (err != null || snap.title == "网页无法打开") "网页无法打开" else snap.title
        val all = lines + extra
        return if (all == snap.lines && title == snap.title) snap else snap.copy(title = title, lines = all)
    }

    /** 3.7.60: GitHub Releases 的 Assets 由 include-fragment 异步加载，页面 onPageFinished 后还要等一会儿才出现 .apk 链接。 */
    private fun waitLazy(maxMs: Long = 2800) {
        val end = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < end) {
            val raw = js(
                "(function(){try{if(document.querySelector('a[href*=\".apk\"]'))return '0';var l=document.querySelectorAll('include-fragment[src]');var c=0;for(var i=0;i<l.length;i++){var s=l[i].getAttribute('src')||'';if(/expanded_assets|releases/i.test(s))c++;}return String(c);}catch(e){return '0';}})()",
                2000,
            )
            val n = jsString(raw).trim().toIntOrNull() ?: 0
            if (n == 0) break
            pause(280)
        }
        pause(180)
    }

    override fun snapshot(): PageSnapshot = exclusive {
        lastTap = null
        // 3.7.242：本地预览刚挂载/重载时，read 也先等目标文档和首帧就绪，避免返回加载中的空白快照。
        if (LocalPreviewServer.isLocalPreviewUrl(status.value.url)) awaitLocalPreviewLoaded(status.value.url, 8000)
        readSnapshot()
    }

    override fun click(id: Int): PageSnapshot? = exclusive {
        lastTap = null
        clickBlocked = null
        lastDownloadMsg = null
        lastDownloadOk = false
        val beforeUrl = status.value.url
        val beforeTitle = status.value.title
        // 3.7.60: 点到的是 .apk 资源链接（如 GitHub Releases 的 IRIDIS-3.7.4.apk）→ 直接用下载器下载（带 Cookie/Referer，真实校验大小），不要只靠 WebView 拦截。
        val apkHref = jsString(js("(function(){try{var e=document.querySelector('[data-iris=\"$id\"]');if(!e||e.tagName!='A')return '';var h=e.href||'';return /\\.apk(?:[?#]|$)/i.test(h)?h:'';}catch(x){return '';}})()"))
        if (apkHref.isNotBlank()) {
            runCatching { startDownload(apkHref, null, null) }.onFailure { e ->
                if (lastDownloadMsg.isNullOrBlank()) { lastDownloadMsg = e.message ?: "下载失败"; lastDownloadOk = false }
            }
            pause(500)
            return@exclusive readSnapshot()
        }
        val t = System.currentTimeMillis()
        val r = js(BrowserScripts.click(id)) ?: return@exclusive null
        if (!r.contains("ok")) return@exclusive null
        lastTap = parseTap(r)
        // 3.7.63: 点的是普通网页链接（a[href]），等页面跳转；一直停在原 URL/标题说明链接被脚本/新窗口拦了。
        val href = jsString(js("window.__irisClickHref||''")).trim()
        settle(t)
        var after = readSnapshot()
        if (href.startsWith("http", true) && href != beforeUrl && after.url == beforeUrl && after.title == beforeTitle) {
            pause(900) // 有的站点链接跳转延迟；再给一次机会，仍停在原页才算拦截
            after = readSnapshot()
        }
        if (href.startsWith("http", true) && href != beforeUrl && after.url == beforeUrl && after.title == beforeTitle) {
            clickBlocked = "nav:$href"
            return@exclusive null
        }
        after
    }

    override fun type(id: Int, text: String, submit: Boolean): PageSnapshot? = exclusive {
        lastTap = null
        clickBlocked = null
        val t = System.currentTimeMillis()
        val r = js(BrowserScripts.type(id, text, submit)) ?: return@exclusive null
        if (!r.contains("ok")) return@exclusive null
        if (!submit) { pause(300); return@exclusive readSnapshot() }
        // 3.7.57: 不再只靠回车（B站新版评论区回车不提交）——先等输入后的按钮渲染出来，再点旁边的「发布」按钮；
        // 没清空就往下滚一屏重试（用户反馈往下滑「发布」才出现），最后把真实结果告诉模型，避免它瞎猜。
        pause(430)
        // 3.7.65: 先确保焦点真的还在评论框（B站评论框失焦会收起工具栏，「发布」按钮不在 DOM/不可见，回车也不会提交）。
        if (jsString(js(BrowserScripts.focusLastInput())) == "ok") pause(280)
        var sub = jsString(js(BrowserScripts.submitLast()))
        if (sub.startsWith("search:")) {
            submitNote = "已提交搜索：" + sub.removePrefix("search:")
            pause(350)
            settle(t)
            return@exclusive readSnapshot()
        }
        pause(1100)
        var present = jsString(js(BrowserScripts.typeStillPresent()))
        if (present == "yes" && sub != "noinput") {
            js(BrowserScripts.scroll("down"))
            pause(500)
            if (jsString(js(BrowserScripts.focusLastInput())) == "ok") pause(280)
            val sub2 = jsString(js(BrowserScripts.submitLast()))
            if (sub2.startsWith("clicked") || sub2 == "enter") sub = sub2
            pause(1100)
            present = jsString(js(BrowserScripts.typeStillPresent()))
        }
        val btn = if (sub.startsWith("clicked")) sub.removePrefix("clicked:") else ""
        submitNote = when {
            sub == "noinput" -> "找不到刚输入的输入框，没有提交"
            present == "no" -> if (btn.isNotEmpty()) "已自动点击「$btn」提交，输入框已清空" else "没找到「发布」按钮，已按 Ctrl+Enter/回车提交，输入框已清空"
            present == "gone" -> if (btn.isNotEmpty()) "已自动点击「$btn」，输入框已消失（多半已发出，请看截图确认）" else "已按回车提交，输入框已消失（请看截图确认）"
            btn.isNotEmpty() -> "已自动点击「$btn」，但输入框里的文字还在——可能没发出去，请看截图确认并用 click(x,y)/click(text=发布) 再点一次"
            else -> "没找到「发布」按钮，已按回车但输入框里的文字还在——请 scroll(direction=down) 后 read 找「发布」按钮再点，或按截图坐标 click(x,y) 点蓝色「发布」按钮"
        }
        settle(t)
        pause(500)
        readSnapshot()
    }

    override fun back(): PageSnapshot = exclusive {
        lastTap = null
        val t = System.currentTimeMillis()
        onMain<Unit> { w, done -> if (w.canGoBack()) w.goBack(); done(Unit) }
        settle(t)
        readSnapshot()
    }

    // ---- 3.7.46: click/scroll/input by text, for pages whose like/btn divs are not <button> ----

    override fun clickText(text: String): PageSnapshot? = exclusive {
        lastTap = null
        clickBlocked = null
        lastDownloadMsg = null
        lastDownloadOk = false
        val beforeUrl = status.value.url
        val beforeTitle = status.value.title
        val t = System.currentTimeMillis()
        val r = js(BrowserScripts.clickText(text))
        if (r == "blocked") { clickBlocked = text; return@exclusive null }
        if (r == null || !r.contains("ok")) return@exclusive null
        lastTap = parseTap(r)
        if (r.startsWith("apk:")) {
            val href = jsString(js("window.__irisApkHref||''")).trim()
            if (href.isNotBlank()) {
                runCatching { startDownload(href, null, null) }.onFailure { e ->
                    if (lastDownloadMsg.isNullOrBlank()) { lastDownloadMsg = e.message ?: "下载失败"; lastDownloadOk = false }
                }
                pause(500)
                return@exclusive readSnapshot()
            }
        }
        settle(t)
        var after = readSnapshot()
        // 3.7.63: 点的是网页链接却没跳转（如必应搜索结果脚本拦了新窗口）——返回 null 并让工具明确报错。
        val href = jsString(js("window.__irisClickHref||''")).trim()
        if (href.startsWith("http", true) && href != beforeUrl && after.url == beforeUrl && after.title == beforeTitle) {
            pause(900)
            after = readSnapshot()
        }
        if (href.startsWith("http", true) && href != beforeUrl && after.url == beforeUrl && after.title == beforeTitle) {
            clickBlocked = "nav:$href"
            return@exclusive null
        }
        after
    }

    override fun lastClickBlocked(): String? = clickBlocked

    /** 3.7.54: 按一下键盘键（默认 Enter）——焦点/上次输入的框在评论框时，回车提交评论。3.7.57: Enter 优先点旁边的发布按钮。 */
    override fun press(key: String): PageSnapshot? = exclusive {
        lastTap = null
        val t = System.currentTimeMillis()
        val k = key.ifBlank { "Enter" }
        // 3.7.65: 用户反馈「点回车的时候并没有在输入」——回车前把焦点放回上次输入的框，等 B站评论框展开出「发布」按钮再提交。
        if (k.equals("Enter", true) && jsString(js(BrowserScripts.focusLastInput())) == "ok") pause(320)
        val r = jsString(js(BrowserScripts.press(k)))
        if (r.startsWith("search:")) {
            submitNote = "已提交搜索：" + r.removePrefix("search:")
            pause(350)
            settle(t)
            return@exclusive readSnapshot()
        }
        if (!r.contains("ok") && !r.startsWith("clicked") && r != "enter") return@exclusive null
        if (k.equals("Enter", true)) {
            pause(1000)
            var present = jsString(js(BrowserScripts.typeStillPresent()))
            var sub = r
            if (present == "yes" && sub != "noinput") {
                js(BrowserScripts.scroll("down"))
                pause(650)
                val r2 = jsString(js(BrowserScripts.submitLast()))
                if (r2.startsWith("clicked") || r2 == "enter") sub = r2
                pause(1000)
                present = jsString(js(BrowserScripts.typeStillPresent()))
            }
            val btn = if (sub.startsWith("clicked")) sub.removePrefix("clicked:") else ""
            submitNote = when {
                present == "no" -> if (btn.isNotEmpty()) "已自动点击「$btn」提交，输入框已清空" else "已按回车提交，输入框已清空"
                present == "gone" -> "输入框已消失（多半已提交，请看截图确认）"
                btn.isNotEmpty() -> "已自动点击「$btn」，但输入框里的文字还在——请看截图确认，没发出去就再用 click(x,y) 点「发布」"
                else -> "已按回车但输入框里的文字还在——请看截图确认，没发出去就 scroll(direction=down) 后点「发布」"
            }
            settle(t)
            pause(500)
            return@exclusive readSnapshot()
        }
        settle(t)
        pause(600)
        readSnapshot()
    }

    override fun lastSubmitNote(): String? = submitNote

    override fun scroll(direction: String): PageSnapshot? = exclusive {
        lastTap = null
        val t = System.currentTimeMillis()
        val r = js(BrowserScripts.scroll(direction))
        pause(700)
        readSnapshot()
    }

    // ---- 3.7.48: 给带视觉的模型「看见」页面 / 按画面坐标点击 ----

    /** JS click/clickText 返回 "ok:<x1000>:<y1000>"（相对视口 0..1000），转成 0..1 的点击位置。 */
    private fun parseTap(raw: String?): Pair<Float, Float>? {
        val m = Regex("ok:(\\d{1,4}):(\\d{1,4})").find(raw ?: return null) ?: return null
        val x = (m.groupValues[1].toFloat() / 1000f).coerceIn(0f, 1f)
        val y = (m.groupValues[2].toFloat() / 1000f).coerceIn(0f, 1f)
        return x to y
    }

    /** 3.7.48: 按截图上的相对位置（x,y ∈ 0..1）点一下——真实触摸事件，能点图片/视频封面/图标等任意元素。 */
    override fun tap(x: Float, y: Float): PageSnapshot? = exclusive {
        lastTap = null
        val fx = x.coerceIn(0f, 1f)
        val fy = y.coerceIn(0f, 1f)
        val t = System.currentTimeMillis()
        val sent = onMain<Boolean>(25_000) { w, done ->
            val vw = w.width.coerceAtLeast(1)
            val vh = w.height.coerceAtLeast(1)
            val px = fx * vw
            val py = fy * vh
            val t0 = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, px, py, 0)
            val up = MotionEvent.obtain(t0, t0 + 64, MotionEvent.ACTION_UP, px, py, 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            val r1 = runCatching { w.dispatchTouchEvent(down) }.getOrDefault(false)
            val r2 = runCatching { w.dispatchTouchEvent(up) }.getOrDefault(false)
            runCatching { down.recycle() }
            runCatching { up.recycle() }
            done(r1 || r2)
        } ?: false
        if (!sent) return@exclusive null
        lastTap = fx to fy
        settle(t)
        readSnapshot()
    }

    /**
     * 3.7.48: 截取当前页面画面（最后一次点击处画红圈），存成 JPEG（cacheDir/browser_shot）。
     * 3.7.49: 长边上限 768 → 1600 —— 小窗里中文只有几像素高，768 缩放后视觉模型根本认不出字；
     * 同时画 250/500/750 坐标网格线，帮模型估 x,y（0-1000 相对坐标）。
     * 返回本机绝对路径，给带视觉的模型（本地 mmproj / 远程多模态）当图片附件看。
     */
    override fun screenshot(): String? = exclusive {
        val marker = lastTap
        lastTap = null // 红圈只标在紧跟这次操作的那张图上
        if (LocalPreviewServer.isLocalPreviewUrl(status.value.url)) waitPreviewReady(10_000)
        var bmp = captureBitmap()
        // 3.7.193：WebView 用 View.draw(Canvas) 抓不到 WebGL 帧缓冲（截图只剩黑底/网格），
        // 本地预览注入的 __irisCanvasShots 会把 canvas 的真实像素导出成 JPEG，这里贴回截图对应位置。
        bmp?.let { overlayWebGLCanvases(it) }
        // 3.7.183：Three.js 页面首次着色器编译/首帧出现前 WebView 可能暂时全白或全黑；
        // 3.7.221：即使 canvas 截图函数返回了数据，如果贴回来仍是纯黑/纯色（首帧未渲染），也要继续等到真实画面。
        val blankDeadline = System.currentTimeMillis() + 25_000
        var blankRetries = 0
        while (bmp != null && looksBlank(bmp) && System.currentTimeMillis() < blankDeadline) {
            runCatching { bmp.recycle() }
            pause(if (blankRetries++ < 2) 500 else 700)
            bmp = captureBitmap()
            bmp?.let { overlayWebGLCanvases(it) }
        }
        val raw = bmp ?: return@exclusive null
        runCatching {
            markGrid(raw)
            if (marker != null) markTap(raw, marker.first, marker.second)
            val maxSide = 1600
            val k = maxSide.toFloat() / maxOf(raw.width, raw.height).coerceAtLeast(1)
            val scaled = if (k >= 1f) raw else Bitmap.createScaledBitmap(raw, (raw.width * k).toInt().coerceAtLeast(1), (raw.height * k).toInt().coerceAtLeast(1), true)
            val dir = File(ctx.cacheDir, "browser_shot").apply { mkdirs() }
            // 只留最近几张，别把缓存越攒越大
            runCatching { dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() } }
            val f = File(dir, "shot_${System.currentTimeMillis()}_${shotSeq++}.jpg")
            lastShotDims = "${scaled.width}x${scaled.height}"
            f.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (scaled !== raw) scaled.recycle()
            raw.recycle()
            f.absolutePath
        }.getOrNull()
    }

    /** 3.7.233：给本地预览截图返回文字画面信息，避免模型只凭截图目测误判「场景只占一小块/渲染区缩小」。 */
    override fun shotInfo(): String? {
        if (lastShotDims.isBlank()) return null
        if (!LocalPreviewServer.isLocalPreviewUrl(_status.value.url)) return null
        val raw = runCatching {
            jsString(js("(function(){try{var vw=Math.round(window.innerWidth||0),vh=Math.round(window.innerHeight||0);var cs=document.querySelectorAll('canvas'),a=[];for(var i=0;i<cs.length&&a.length<4;i++){var c=cs[i];if(c.id==='__iris_mirror')continue;var r=c.getBoundingClientRect?c.getBoundingClientRect():null;if(!r||r.width<1||r.height<1)continue;a.push(Math.round(r.width)+'x'+Math.round(r.height));}var fr=(typeof window.__irisFrames==='number')?Math.round(window.__irisFrames):-1;return vw+'|'+vh+'|'+a.join(',')+'|'+fr;}catch(e){return '';}})()", 8_000))
        }.getOrNull()?.trim().orEmpty()
        val parts = raw.split('|')
        if (parts.size < 4) return null
        val vw = parts[0].toIntOrNull() ?: return null
        val vh = parts[1].toIntOrNull() ?: return null
        val canvases = parts[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val frames = parts[3].toIntOrNull() ?: -1
        val full = canvases.any { it == "${vw}x${vh}" }
        val sb = StringBuilder("【画面信息】截图 ${lastShotDims} 像素；视口 ${vw}x${vh}")
        if (canvases.isEmpty()) sb.append("；当前快照未检测到可见画布（若页面仍在加载，稍后再 shot 确认）")
        else {
            sb.append("，真实画布显示 ${canvases.joinToString(", ")}")
            if (full) sb.append("（画布铺满视口 100%，整张截图都是渲染区）")
        }
        if (frames >= 0) sb.append("，已渲染 $frames 帧")
        sb.append("。坐标刻度 0–1000 是相对值，不是图片像素宽度。")
        return sb.toString()
    }

    /** 3.7.49: 淡青网格（25%/50%/75%）+ 250/500/750 刻度标签，视觉模型可据此报出更准的 x,y。 */
    private fun markGrid(b: Bitmap) {
        val c = Canvas(b)
        val w = b.width.toFloat()
        val h = b.height.toFloat()
        if (w < 80f || h < 80f) return
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(60, 0, 190, 255)
            strokeWidth = (w * 0.0022f).coerceIn(2f, 5f)
            style = Paint.Style.STROKE
        }
        for (k in 1..3) {
            val f = k / 4f
            c.drawLine(w * f, 0f, w * f, h, line)
            c.drawLine(0f, h * f, w, h * f, line)
        }
        val ts = (w * 0.030f).coerceIn(18f, 42f)
        val bg = Paint().apply { color = Color.argb(120, 0, 0, 0) }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(120, 235, 255)
            textSize = ts
            typeface = Typeface.DEFAULT_BOLD
        }
        for (k in 1..3) {
            val label = (k * 250).toString()
            val f = k / 4f
            val tw = tp.measureText(label)
            // 顶边（竖线旁）
            c.drawRect(w * f + 4f, 2f, w * f + tw + ts * 0.6f + 4f, ts * 1.35f + 2f, bg)
            c.drawText(label, w * f + ts * 0.3f + 4f, ts * 1.15f + 2f, tp)
            // 左边（横线旁）
            c.drawRect(2f, h * f - ts * 1.35f - 2f, tw + ts * 0.6f + 2f, h * f - 4f, bg)
            c.drawText(label, ts * 0.3f + 2f, h * f - ts * 0.25f - 4f, tp)
        }
    }

    /**
     * 3.7.193：把页面里可见 WebGL canvas 的当前帧贴回 WebView 截图。
     * 本地预览的 WEBGL_CAPTURE_HOOK 暴露 window.__irisCanvasShots(maxSide, quality)，
     * 返回 {x,y,w,h,data}（位置按视口归一化，data 是 JPEG base64）；非本地页面没有该函数时返回 false。
     */
    private fun overlayWebGLCanvases(target: Bitmap): Boolean {
        val raw = runCatching {
            js("(function(){try{return (typeof window.__irisCanvasShots==='function')?window.__irisCanvasShots(1024,0.84):'[]';}catch(e){return '[]';}})()", 20_000)
        }.getOrNull() ?: return false
        val json = jsString(raw).trim()
        if (json.isEmpty() || json == "[]" || json == "null") return false
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return false
        if (arr.length() == 0) return false
        var drawn = false
        val canvas = Canvas(target)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (i in 0 until minOf(arr.length(), 4)) {
            val o = arr.optJSONObject(i) ?: continue
            val data = o.optString("data")
            if (data.isBlank()) continue
            val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: continue
            val src = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull() ?: continue
            val tw = target.width
            val th = target.height
            val x = (o.optDouble("x", 0.0).toFloat() * tw).toInt()
            val y = (o.optDouble("y", 0.0).toFloat() * th).toInt()
            val w = (o.optDouble("w", 0.0).toFloat() * tw).toInt()
            val h = (o.optDouble("h", 0.0).toFloat() * th).toInt()
            if (w > 0 && h > 0) {
                runCatching {
                    canvas.drawBitmap(src, Rect(0, 0, src.width, src.height), Rect(x, y, x + w, y + h), paint)
                }
                drawn = true
            }
            runCatching { src.recycle() }
        }
        return drawn
    }

    /** Draws the WebView (same view the user sees in the mini window) into a bitmap. Caller holds [gate]. */
    private fun captureBitmap(): Bitmap? = onMain<Bitmap?>(25_000) { w, done ->
        val b = runCatching {
            val vw = w.width.coerceAtLeast(1)
            val vh = w.height.coerceAtLeast(1)
            val bm = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888)
            val c = Canvas(bm)
            c.drawColor(Color.WHITE)
            w.draw(c)
            bm
        }.getOrNull()
        done(b)
    }

    /** A single flat colour means the WebView hasn't committed a frame yet (often all-white). */
    private fun looksBlank(b: Bitmap): Boolean {
        val first = b.getPixel(b.width / 2, b.height / 2)
        for (ix in 1..9) for (iy in 1..9) {
            val px = b.getPixel(b.width * ix / 10, b.height * iy / 10)
            if (px != first) return false
        }
        return true
    }

    /** 3.7.48: red target ring + white halo at the last click, so the vision model sees where it clicked. */
    private fun markTap(b: Bitmap, fx: Float, fy: Float) {
        val c = Canvas(b)
        val x = fx * b.width
        val y = fy * b.height
        val r = (b.width * 0.03f).coerceIn(16f, 64f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.style = Paint.Style.STROKE
        p.color = Color.WHITE
        p.strokeWidth = r * 0.42f
        c.drawCircle(x, y, r * 1.2f, p)
        p.color = Color.rgb(255, 45, 45)
        p.strokeWidth = r * 0.34f
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.FILL
        c.drawCircle(x, y, r * 0.24f, p)
    }

    override fun findInput(label: String): Int? = exclusive {
        val r = js(BrowserScripts.findInput(label)) ?: return@exclusive null
        r.trim().trim('"').toIntOrNull()
    }

    // ---- 3.7.43: 下载（3.7.44 改为同步自下载，能拿到真实进度与结果） ----

    override fun download(url: String): String = startDownload(url, null, null)

    override fun lastDownloadName(): String? = lastDownload
    override fun lastDownloadMessage(): String? = lastDownloadMsg
    override fun lastDownloadSucceeded(): Boolean = lastDownloadOk

    private fun memAvailableMiB(): Long = runCatching {
        File("/proc/meminfo").readLines().firstOrNull { it.startsWith("MemAvailable:") }
            ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.div(1024L) ?: -1L
    }.getOrDefault(-1L)

    /**
     * 3.7.185/3.7.189：MobiInfer 官方 MoE 预填充硬下限是 512 MiB + 本轮 chunk（约 34 MiB），
     * 内置浏览器（本地预览/搜索页）在后台隐藏后系统 MemAvailable 常只剩 480–540 MiB，下一轮生成就被官方内存保护拒绝。
     * 每次模型推理前检查系统可用内存：低于 thresholdMiB 时清理图片缓存、销毁后台隐藏的 WebView 并 GC，
     * 真正释放 Chromium 渲染进程内存；下次浏览器操作会自动重建并恢复地址（Cookie/登录态保留）。
     * 用户正停留在浏览器页面（parent != null）时不销毁，避免打断观看或登录。
     * [waitMs] 是销毁后等待内核把内存还给 MemAvailable 的最长时间（重试路径传 0 表示立即返回，由调用方轮询）。
     */
    fun releaseMemoryForModel(thresholdMiB: Long = 700L, targetMiB: Long = 580L, waitMs: Long = 3000L) {
        val before = memAvailableMiB()
        if (before < 0 || before >= thresholdMiB) return
        // 3.7.192：内存紧张时连聊天正文里的内嵌 HTML/GenUI 预览 WebView 一起释放（占位可点按重载）。
        runCatching { com.iris.localai.util.WebViewMemoryGate.requestInlineRelease() }
        // 3.7.189：先清可重建的缓存并 GC；后台 WebView 无论本地预览还是搜索页都销毁（只保留恢复地址）。
        runCatching { com.iris.localai.util.MemoryRelief.clearAppCaches() }
        val done = CountDownLatch(1)
        main.post {
            try {
                val w = view
                val u = status.value.url
                // 3.7.192：不只看 parent == null；挂在已隐藏/离屏容器里的 WebView 也释放，先摘除再销毁。
                if (w != null && (w.parent == null || !w.isShown)) {
                    val wasAttached = w.parent != null
                    restoreUrl = u
                    runCatching { (w.parent as? android.view.ViewGroup)?.removeView(w) }
                    runCatching { w.stopLoading() }
                    runCatching { w.onPause() }
                    runCatching { w.removeAllViews() }
                    runCatching { w.destroy() }
                    view = null
                    _status.value = Status()
                    android.util.Log.i("IrisWebView", "released hidden browser to free memory (url=$u, attached=$wasAttached)")
                }
            } finally {
                done.countDown()
            }
        }
        runCatching { done.await(1500, TimeUnit.MILLISECONDS) }
        runCatching { com.iris.localai.util.MemoryRelief.clearAppCaches() }
        // 销毁 WebView 后渲染进程退出需要一点时间；等到可用内存至少回到 targetMiB（文字 580 = 512 下限 + 34 chunk；
        // 3.7.186 识图轮提高到 700，给视觉编码/图片 embedding 留更多余量）或最多 waitMs 再开始预填充。
        val deadline = System.currentTimeMillis() + waitMs.coerceAtLeast(0L)
        while (waitMs > 0L && System.currentTimeMillis() < deadline) {
            val now = memAvailableMiB()
            if (now < 0 || now >= targetMiB) break
            try { Thread.sleep(120L) } catch (ie: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        android.util.Log.i("IrisWebView", "memory guard before=${before}MiB after=${memAvailableMiB()}MiB target=${targetMiB}MiB")
    }

    /** 3.7.46: 关闭浏览器——停止加载并清空当前页面（下次 open 重新加载，Cookie/登录态保留）。 */
    fun closeSession() {
        _status.value = Status()
        main.post {
            runCatching { view?.stopLoading() }
            runCatching { view?.loadUrl("about:blank") }
            runCatching { view?.clearHistory() }
        }
    }

    /** Downloads [url] into Download/IRIDIS/downloads and blocks until done. Errors are thrown with a clear reason. */
    private fun startDownload(url: String, userAgent: String?, preferredName: String?): String {
        if (url.startsWith("data:", true)) return saveDataUrl(url)
        if (url.startsWith("blob:", true)) throw IllegalStateException("这是网页临时生成的文件（blob），暂不能直接下载；请让页面提供普通 http 下载链接")
        val ua = userAgent ?: runCatching { view?.settings?.userAgentString }.getOrNull()
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val referer = runCatching { view?.url }.getOrNull()?.takeIf { it.startsWith("http") }
        val r = IrisDownloads.download(ctx, url, preferredName, ua, cookie, referer)
        if (r.status == IrisDownloads.Status.DONE) {
            lastDownload = r.name
            lastDownloadMsg = r.message
            lastDownloadOk = true
            return r.message + "（大小 ${r.done} 字节，已校验）"
        }
        lastDownload = r.name.takeIf { it.isNotBlank() }
        lastDownloadMsg = r.message
        lastDownloadOk = false
        throw IllegalStateException(r.message)
    }

    /** data: URL (small inline files) → file under Download/IRIDIS/downloads. */
    private fun saveDataUrl(url: String): String {
        val comma = url.indexOf(',')
        if (comma < 0) throw IllegalArgumentException("无效的 data URL")
        val meta = url.substring(5, comma)
        val payload = url.substring(comma + 1)
        val bytes = if (meta.contains("base64", true)) android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
            else java.net.URLDecoder.decode(payload, "UTF-8").toByteArray()
        val ext = when {
            meta.contains("image/png", true) -> "png"
            meta.contains("image/jpeg", true) -> "jpg"
            meta.contains("application/pdf", true) -> "pdf"
            meta.contains("text/", true) -> "txt"
            else -> "bin"
        }
        val name = "iris_" + System.currentTimeMillis() + "." + ext
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "IRIDIS/downloads")
        dir.mkdirs()
        val f = File(dir, name)
        f.writeBytes(bytes)
        lastDownload = name
        lastDownloadMsg = "已保存：Download/IRIDIS/downloads/$name（${bytes.size} 字节）"
        lastDownloadOk = true
        return lastDownloadMsg!!
    }

    // ---- 2.0.0 浏览器搜索: same WebView, cookies and network checks as the browser tool ----

    private val searchOps = object : SearchPageOps {
        override fun load(url: String) = navigate(url)
        override fun eval(script: String): String? = js(script)
        override fun evalAndSettle(script: String): String? {
            val t = System.currentTimeMillis()
            val r = js(script)
            settle(t)
            return r
        }
        override fun pause(ms: Long) = this@WebViewBrowser.pause(ms)
    }

    /**
     * 3.7.40: 用真实 WebView 打开百度识图（graph.baidu.com）上传图片并读取渲染后的识别结果与相似图候选。
     * 走真实页面 + Cookie + 页面自己的上传逻辑，比直接 POST upload 接口稳定（接口已加 acs-token/风控，常返回 Reject）。
     * 调用方：ImageSearchTool。失败返回 null（调用方再退回 HTTP 百度/Lens）。
     */
    fun reverseImageSearchBaidu(imageBytes: ByteArray, progress: ((String) -> Unit)? = null, budgetMs: Long = 30_000): String? = exclusive {
        val sharedDir = File(ctx.cacheDir, "shared").apply { mkdirs() }
        val temp = File(sharedDir, "iris_rev_${System.currentTimeMillis()}.jpg")
        runCatching { temp.writeBytes(imageBytes) }.getOrNull() ?: return@exclusive null
        val w = onMain<WebView>(25_000) { v, done -> done(v) }
        val oldUa = w?.settings?.userAgentString
        val pcUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
        try {
            if (w != null) onMain<Unit>(5_000) { v, done -> v.settings.userAgentString = pcUa; done(Unit) }
            progress?.invoke("正在用应用内浏览器打开百度识图…")
            runCatching { navigate("https://graph.baidu.com/pcpage/index?tpl_from=pc") }
            // 等待页面出现 input[type=file]
            var hasInput = false
            val inputDeadline = System.currentTimeMillis() + minOf(budgetMs, 20_000)
            while (System.currentTimeMillis() < inputDeadline) {
                val n = js("(function(){return document.querySelectorAll('input[type=file]').length})()")?.trim()?.toIntOrNull() ?: 0
                if (n > 0) { hasInput = true; break }
                pause(300)
            }
            if (!hasInput) return@exclusive null
            pause(600)
            pendingUploadPath = temp.absolutePath
            uploadPicked = false
            progress?.invoke("正在上传图片到百度识图…")
            // 3.7.41: 不依赖需要用户手势的 file chooser——直接把 JPEG 字节注入页面 input[type=file]（DataTransfer + change 事件），
            // 页面自己的上传逻辑会带 Acs-Token 上传并跳转结果页；失败再退回 click() + onShowFileChooser。
            val b64 = android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP)
            val inject = jsString(js("""(function(){try{var b64='$b64';var bin=atob(b64);var len=bin.length;var arr=new Uint8Array(len);for(var i=0;i<len;i++)arr[i]=bin.charCodeAt(i);var file=new File([arr],'image.jpg',{type:'image/jpeg'});var list=document.querySelectorAll('input[type=file]');if(!list.length)return 'noinput';var inp=list[0];var dt=new DataTransfer();dt.items.add(file);inp.files=dt.files;try{inp.dispatchEvent(new Event('input',{bubbles:true}));}catch(e){}try{inp.dispatchEvent(new Event('change',{bubbles:true}));}catch(e){}return 'ok:'+(inp.files?inp.files.length:0);}catch(e){return 'err:'+e;}})()""", 20_000))
            if (!inject.contains("ok")) {
                js("""(function(){var list=document.querySelectorAll('input[type=file]');if(!list.length)return 'noinput';var i=list[0];try{i.style.display='block';i.style.visibility='visible';i.style.opacity='1';i.style.width='1px';i.style.height='1px';i.removeAttribute('hidden');}catch(e){}try{i.click();}catch(e){return 'err';}return 'ok';})()""")
                // 等 onShowFileChooser 取走文件
                for (i in 0 until 20) { if (uploadPicked) break; pause(150) }
            }
            progress?.invoke("正在等待百度识图结果…")
            // 等结果页：URL 变成 /s? 或出现识别块/相似图容器
            var ready = false
            val deadline = System.currentTimeMillis() + budgetMs
            while (System.currentTimeMillis() < deadline) {
                val raw = js("""(function(){var u=location.href||'';var g=document.querySelector('.graph-guess-word');var s=document.querySelector('.graph-similar,.graph-product-list,.graph-search-result');var b=(document.body&&document.body.innerText||'');return JSON.stringify({u:u,g:g?(g.innerText||''):'',s:!!s,l:b.length,k:b.indexOf('图中可能是')>=0});})()""")
                val st = runCatching { JSONObject(jsString(raw)) }.getOrNull()
                if (st != null) {
                    val u = st.optString("u"); val g = st.optString("g"); val s = st.optBoolean("s")
                    if (u.contains("/s?") && (g.isNotBlank() || s || st.optBoolean("k"))) { ready = true; break }
                }
                pause(500)
            }
            if (!ready) pause(1800) else pause(1200)
            progress?.invoke("正在读取百度识图结果…")
            val raw = js("""(function(){
function clean(x){return (x||'').replace(/\s+/g,' ').trim();}
var rec=clean((document.querySelector('.graph-guess-word')||{}).innerText||'');
var cards=[],seen={};
function add(t,h,i){t=clean(t).slice(0,140);i=(i||'').slice(0,300);h=(h||'').slice(0,260);var k=(t||i).slice(0,70);if(!k||seen[k])return;if(!t&&!i)return;seen[k]=1;cards.push({t:t,h:h,i:i});}
document.querySelectorAll('.graph-similar a,.graph-product-list a,[class*=similar] a,[class*=card] a,[class*=result] a').forEach(function(a){
  var img=a.querySelector('img');var t=clean(a.innerText||a.getAttribute('title')||'');
  if(img)t=t||clean(img.getAttribute('alt')||img.getAttribute('title')||'');
  add(t,a.href||'',img?(img.currentSrc||img.src||''):'');
});
document.querySelectorAll('img[alt]').forEach(function(img){var t=clean(img.getAttribute('alt')||'');if(t.length>=3&&t.length<=120)add(t,'',img.currentSrc||img.src||'');});
var body=clean((document.body&&document.body.innerText)||'').slice(0,4200);
var links=[];document.querySelectorAll('a[href^="http"]').forEach(function(a){var t=clean(a.innerText||a.getAttribute('title')||'');var h=a.href||'';if(t.length>=2&&t.length<=120&&!/baidu\.com/.test(h)){links.push(t+' — '+h.slice(0,200));}});
links=links.filter(function(x,i,arr){return arr.indexOf(x)===i;}).slice(0,25);
return JSON.stringify({u:location.href||'',title:document.title||'',rec:rec,body:body,cards:cards.slice(0,30),links:links});
})()""")
            val o = runCatching { JSONObject(jsString(raw)) }.getOrNull() ?: return@exclusive null
            var rec = o.optString("rec").trim()
            val body = o.optString("body").trim()
            if (rec.isBlank()) rec = Regex("图中可能是[^\\n，。]{1,40}").find(body)?.value?.trim().orEmpty()
            val cards = o.optJSONArray("cards")
            val links = o.optJSONArray("links")
            val pageUrl = o.optString("u")
            val onResult = pageUrl.contains("/s?")
            // 3.7.46: 只有真正出了识别语/相似卡片，或在结果页（/s?...）上读到内容才算成功；
            // 上传失败时页面只是普通首页（body 非空），以前会被误当成有结果返回一堆首页文字。
            val hasData = rec.isNotBlank() || (cards?.length() ?: 0) > 0 || (onResult && ((links?.length() ?: 0) > 0 || body.length > 20))
            if (!hasData) return@exclusive null
            val out = StringBuilder("【百度识图】\n")
            if (rec.isNotBlank()) out.append("识别语：").append(rec).append("\n")
            if (cards != null && cards.length() > 0) {
                out.append("相似图/卡片标题候选：\n")
                var added = 0
                for (i in 0 until cards.length()) {
                    val c = cards.optJSONObject(i) ?: continue
                    val t = c.optString("t").trim(); val h = c.optString("h").trim()
                    if (t.isBlank() && h.isBlank()) continue
                    out.append("${++added}. ${t.ifBlank { "（无标题图片）" }}")
                    if (h.isNotBlank()) out.append(" — $h")
                    out.append("\n")
                    if (added >= 8) break
                }
            }
            if (links != null && links.length() > 0) {
                out.append("相关网页标题：\n")
                for (i in 0 until minOf(links.length(), 6)) {
                    val l = links.optString(i).trim()
                    if (l.isNotBlank()) out.append("- $l\n")
                }
            }
            if (body.isNotBlank()) {
                // 页面正文里常包含“图中可能是…/相关搜索/相似图片/来源站点”，截取前 1200 字给模型判断
                out.append("页面可见文字（截取）：\n").append(body.take(600)).append("\n")
            }
            out.toString().trim()
        } catch (t: Throwable) {
            null
        } finally {
            pendingUploadPath = null
            uploadPicked = false
            runCatching { temp.delete() }
            if (w != null && oldUa != null) runCatching { onMain<Unit>(3_000) { v, done -> v.settings.userAgentString = oldUa; done(Unit) } }
        }
    }

    /**
     * 3.7.42: 360 识图（st.so.com，国内直连）真实页面反查：直接注入图片到 input[type=file]，等待结果页并读取文字/候选标题。
     * 用于补充百度识图（电影/动漫/人物等），失败返回 null。
     */
    fun reverseImageSearch360(imageBytes: ByteArray, progress: ((String) -> Unit)? = null): String? = exclusive {
        val w = onMain<WebView>(25_000) { v, done -> done(v) }
        val oldUa = w?.settings?.userAgentString
        val pcUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
        try {
            if (w != null) onMain<Unit>(5_000) { v, done -> v.settings.userAgentString = pcUa; done(Unit) }
            progress?.invoke("正在用应用内浏览器打开360识图…")
            runCatching { navigate("https://st.so.com/") }
            var hasInput = false
            for (i in 0 until 45) {
                val n = js("(function(){return document.querySelectorAll('input[type=file]').length})()")?.trim()?.toIntOrNull() ?: 0
                if (n > 0) { hasInput = true; break }
                pause(300)
            }
            if (!hasInput) return@exclusive null
            pause(400)
            progress?.invoke("正在上传图片到360识图…")
            val b64 = android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP)
            val inject = jsString(js("""(function(){try{var b64='$b64';var bin=atob(b64);var len=bin.length;var arr=new Uint8Array(len);for(var i=0;i<len;i++)arr[i]=bin.charCodeAt(i);var file=new File([arr],'image.jpg',{type:'image/jpeg'});var list=document.querySelectorAll('input[type=file]');if(!list.length)return 'noinput';var inp=list[0];var dt=new DataTransfer();dt.items.add(file);inp.files=dt.files;try{inp.dispatchEvent(new Event('input',{bubbles:true}));}catch(e){}try{inp.dispatchEvent(new Event('change',{bubbles:true}));}catch(e){}return 'ok:'+(inp.files?inp.files.length:0);}catch(e){return 'err:'+e;}})()""", 20_000))
            if (!inject.contains("ok")) return@exclusive null
            progress?.invoke("正在等待360识图结果…")
            var ready = false
            val deadline = System.currentTimeMillis() + 25_000
            while (System.currentTimeMillis() < deadline) {
                val raw = js("""(function(){var b=(document.body&&document.body.innerText||'');return JSON.stringify({u:location.href||'',b:b.slice(0,1500)});})()""")
                val st = runCatching { JSONObject(jsString(raw)) }.getOrNull()
                if (st != null) {
                    val u = st.optString("u"); val b = st.optString("b")
                    if (u.contains("st.so.com/r") && (b.contains("相似图片") || b.contains("图片尺寸"))) { ready = true; break }
                }
                pause(500)
            }
            if (!ready) pause(1500) else pause(2200)
            progress?.invoke("正在读取360识图结果…")
            val raw = js("""(function(){
function clean(x){return (x||'').replace(/\s+/g,' ').trim();}
var b=clean((document.body&&document.body.innerText)||'');
var i=b.indexOf('图片尺寸'); if(i<0)i=b.indexOf('相似图片');
if(i>0)b=b.slice(i); else b='';
var titles=[],seen={};
document.querySelectorAll('img[alt],a[title],a').forEach(function(e){var t=clean(e.getAttribute?e.getAttribute('alt')||e.getAttribute('title')||e.innerText:'');if(t.length>=2&&t.length<=100&&!/^(搜索|360|图片|相似图片|其他尺寸搜索|暂无|反馈|登录)$/.test(t)&&!seen[t]){seen[t]=1;titles.push(t);}});
return JSON.stringify({u:location.href||'',title:document.title||'',body:b.slice(0,1800),titles:titles.slice(0,25)});
})()""")
            val o = runCatching { JSONObject(jsString(raw)) }.getOrNull() ?: return@exclusive null
            val body = o.optString("body").trim()
            val titles = o.optJSONArray("titles")
            val hasData = body.isNotBlank() || (titles?.length() ?: 0) > 0
            if (!hasData) return@exclusive null
            val out = StringBuilder("【360识图】\n")
            val u = o.optString("u"); if (u.isNotBlank()) out.append("结果页：").append(u).append("\n")
            if (titles != null && titles.length() > 0) {
                out.append("候选标题：\n"); var added = 0
                for (i in 0 until titles.length()) {
                    val t = titles.optString(i).trim()
                    if (t.isBlank()) continue
                    out.append("${++added}. $t\n"); if (added >= 8) break
                }
            }
            if (body.isNotBlank()) out.append("页面可见文字（截取）：\n").append(body.take(600)).append("\n")
            out.toString().trim()
        } catch (t: Throwable) {
            null
        } finally {
            if (w != null && oldUa != null) runCatching { onMain<Unit>(3_000) { v, done -> v.settings.userAgentString = oldUa; done(Unit) } }
        }
    }

    /** The page is left on the results, so the 浏览器 page shows what was searched. */
    override fun <T> withSearchPage(block: (SearchPageOps) -> T): T = exclusive { block(searchOps) }

    /** 可中断的等待：工具经 runInterruptible 运行，取消时线程被中断，这里立即抛出 InterruptedException。 */
    private fun pause(ms: Long) {
        if (Thread.interrupted()) throw InterruptedException()
        Thread.sleep(ms)
    }

    private companion object {
        const val BUSY_WAIT_S = 90L
        /** 3.7.45: 桌面版 Chrome UA（Windows），内置浏览器默认用它，网站给电脑版页面。 */
        const val UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}

/**
 * the in-app browser's address checks (see [WebViewBrowser]). WebView resolves names
 * itself, so unlike web_fetch this cannot pin the checked address: it keeps the agent's browser off
 * local names, private literals and names that resolve inside, not a determined DNS rebinding.
 */
object BrowserNet {
    fun obviouslyLocal(url: String?): Boolean = url != null && NetGuard.obviouslyLocal(url)

    /** True when [host] resolves to public addresses only; any failure refuses. */
    fun resolvesPublic(host: String?): Boolean = runCatching { NetGuard.resolvePublic(host); true }.getOrDefault(false)

    fun refusal(): WebResourceResponse = WebResourceResponse(
        "text/plain", "utf-8", 403, "Forbidden", mapOf("Cache-Control" to "no-store"),
        java.io.ByteArrayInputStream(NetGuard.REFUSED.toByteArray(Charsets.UTF_8)),
    )
}

/** The page scripts and their result parsing (parsing unit-tested). */
object BrowserScripts {
    private val json = Json { ignoreUnknownKeys = true }

    // 3.7.49: 穿进 Shadow DOM（B站新版评论区是 <bili-comments> 自定义元素，输入框/发布按钮/评论都在它的 shadowRoot 里，
    // 普通 document.querySelectorAll 完全看不到——模型「识别不出评论区」的根因）。以下脚本统一用递归 all() 收集全页元素。
    val SNAPSHOT = """
(function(){
var SEL='a[href],button,input,textarea,select,[role=button],[role=link],[role=tab],[role=menuitem],[role=textbox],[onclick],summary,button[aria-label],[class*="like"],[class*="btn"],[class*="button"],[contenteditable]:not([contenteditable="false"]),[tabindex]';
var BLOCK=/^(P|DIV|LI|TR|H[1-6]|SECTION|ARTICLE|HEADER|FOOTER|NAV|UL|OL|TABLE|FORM|MAIN|ASIDE|BR|DT|DD|BLOCKQUOTE|PRE)$/;
var out=[],cur='',n=0;
function all(root,o){var l=root.querySelectorAll('*');for(var i=0;i<l.length;i++){var e=l[i];if(e.shadowRoot)all(e.shadowRoot,o);o.push(e);}return o;}
all(document,[]).forEach(function(e){if(e.hasAttribute&&e.hasAttribute('data-iris'))e.removeAttribute('data-iris');});
function flush(){var t=cur.replace(/\s+/g,' ').trim();if(t)out.push(t);cur='';}
function vis(e){if(e.offsetWidth||e.offsetHeight||e.getClientRects().length)return true;try{return getComputedStyle(e).display=='contents';}catch(x){return false;}}
function clean(s){return (s||'').replace(/\s+/g,' ').trim();}
function label(e){var t=clean(e.innerText||'');var x=clean(e.getAttribute('aria-label')||e.getAttribute('title')||'');if(x&&t&&t.indexOf(x)<0&&x.length<=24&&t.length<=40)t=t+' ('+x+')';else if(!t)t=x||clean(e.getAttribute('placeholder')||e.getAttribute('data-placeholder')||e.getAttribute('aria-placeholder')||e.getAttribute('alt')||e.name||'');if(!t){var i=e.querySelector&&e.querySelector('img[alt]');if(i)t=clean(i.alt);}return t.slice(0,80);}
// 3.7.54/3.7.56: B站等页面同时有「弹幕输入框」和「评论输入框」，评论可回车或滚到底点「发布」——在快照里直接标清楚，避免小模型点错弹幕的「发送」。
function hint(e,l){var s=(l||'');try{var n=e,k=0;while(n&&k++<14){s+=' '+(n.tagName||'')+' '+(n.id||'')+' '+(typeof n.className=='string'?n.className:'');n=n.parentNode||n.host;}}catch(x){}if(s.indexOf('弹幕')>=0||s.toLowerCase().indexOf('danmaku')>=0||s.toLowerCase().indexOf('dm-wrap')>=0)return ' ←弹幕框，不是评论';if(s.indexOf('评论')>=0||s.toLowerCase().indexOf('comment')>=0)return ' ←评论框（可回车提交；没发出去就滚到下方点「发布」按钮）';return '';}
function nearDm(e){var r=e.getBoundingClientRect();var best=null,bd=1e18;all(document,[]).forEach(function(x){if(!x.matches)return;if(!x.matches('input,textarea,[contenteditable]:not([contenteditable="false"]),[role=textbox]'))return;if(!vis(x))return;var q=x.getBoundingClientRect();if(q.width>700||q.height>300)return;var h=clean((x.getAttribute('placeholder')||'')+' '+(x.getAttribute('data-placeholder')||'')+' '+(x.getAttribute('aria-label')||'')+' '+(typeof x.className=='string'?x.className:''));var isDm=h.indexOf('弹幕')>=0||/danmaku|bpx-player-dm|dm-wrap|dm-input|dm-textarea/i.test(h);var dx=Math.max(0,Math.max(q.left-r.right,r.left-q.right));var dy=Math.max(0,Math.max(q.top-r.bottom,r.top-q.bottom));var d=dx*dx+dy*dy;if(d<bd){bd=d;best=x;}});if(!best||bd>90000)return false;var h2=clean((best.getAttribute('placeholder')||'')+' '+(best.getAttribute('data-placeholder')||'')+' '+(best.getAttribute('aria-label')||'')+' '+(typeof best.className=='string'?best.className:''));return h2.indexOf('弹幕')>=0||/danmaku|bpx-player-dm|dm-wrap|dm-input|dm-textarea/i.test(h2);}
function linkNote(e,l){try{var h=(e.href||e.getAttribute('href')||'');var lo=h.toLowerCase();var s=(l||'')+' '+(typeof e.className=='string'?e.className:'')+' '+(e.getAttribute('data-type')||'');if(/\.apk(?:[?#]|$)/i.test(h))return ' [APK下载链接，点它下载]';if(/\/video\/(bv[0-9a-z]+|av\d+)/i.test(h))return ' [视频]';if(/live\.bilibili\.com|\/live\//i.test(lo))return ' [直播，不是视频]';if(/blackboard|activity|act-|promo|marketing|cm\.bilibili|advert|\/ad\b|\/ads?\/|campaign|mall\.bilibili|showroom/i.test(lo)||/(广告|推广|活动|创作激励|充能季|立即参与|立即下载|去看看|了解更多|下载客户端)/.test(s))return ' [活动/广告/推广，不是视频]';}catch(x){}return '';}
function desc(e){var tag=e.tagName.toLowerCase();
 if(tag=='input'){var ty=(e.type||'text').toLowerCase();if(ty=='hidden')return null;var v=(ty=='password')?(e.value?'***':''):(e.value||'');if(ty=='checkbox'||ty=='radio')v=e.checked?'checked':'unchecked';var lb=label(e);return 'input:'+ty+' "'+lb+'"'+(v?' = '+v.slice(0,60):'')+((ty=='checkbox'||ty=='radio')?'':hint(e,lb));}
 if(tag=='textarea'){var lb=label(e);return 'textarea "'+lb+'"'+(e.value?' = '+e.value.slice(0,60):'')+hint(e,lb);}
 if(e.isContentEditable||e.getAttribute('role')=='textbox'){var rv=clean(e.innerText||'');var lb=label(e);return 'input:rich "'+lb+'"'+(rv?' = '+rv.slice(0,60):'')+hint(e,lb);}
 if(tag=='select'){var o=e.options[e.selectedIndex];return 'select "'+label(e).slice(0,30)+'" = '+(o?o.text:'');}
 if(tag=='a'){var l=label(e);if(!l)l=clean(e.getAttribute('aria-label')||e.getAttribute('title')||'');if(!l)return null;return 'link "'+l+'"'+linkNote(e,l);}
 var l2=label(e);
 if(l2&&/^(发送|发布|提交|发表)$/.test(l2)){if(nearDm(e))l2=l2+'（发弹幕，不是评论）';else if(/^(发布|发表)$/.test(l2))return 'button "'+l2+'" ←发布按钮（评论框打好字后点它提交；发弹幕不在这里）';}
 return l2?'button "'+l2+'"':null;}
function isWrap(e){try{var t=e.tagName;if(/^(DIV|SECTION|MAIN|ARTICLE|ASIDE|HEADER|FOOTER|NAV|FORM|TABLE|UL|OL|TBODY)$/.test(t)){var role=(e.getAttribute('role')||'').toLowerCase();if(/^(button|link|tab|menuitem|textbox|checkbox|radio|switch|combobox)$/.test(role)||e.hasAttribute('onclick')||e.isContentEditable)return false;if(e.querySelectorAll('a,button,input,textarea,select,[role=button],[role=link]').length>=3)return true;if(((e.innerText||'').trim()).length>80)return true;}}catch(x){}return false;}
function walk(node){for(var c=node.firstChild;c;c=c.nextSibling){
 if(c.nodeType==3){cur+=' '+c.textContent;continue;}
 if(c.nodeType!=1)continue;
 if(c.id=='__iris_err_box')continue;
 var tag=c.tagName;if(/^(SCRIPT|STYLE|NOSCRIPT|SVG|TEMPLATE|IFRAME|CANVAS|SLOT)$/.test(tag))continue;
 if(!vis(c))continue;
 if(c.matches(SEL)&&!isWrap(c)){var d=desc(c);if(d){flush();n++;c.setAttribute('data-iris',n);out.push('['+n+'] '+d);}if(c.shadowRoot){flush();walk(c.shadowRoot);flush();}continue;}
 var b=BLOCK.test(tag);if(b)flush();walk(c);
 if(c.shadowRoot){flush();walk(c.shadowRoot);flush();}
 if(b)flush();}}
if(document.body)walk(document.body);flush();
var __e=(window.__irisJsErrors||[]);for(var __i=0;__i<__e.length&&__i<6;__i++){var __s='[页面脚本错误] '+String(__e[__i]).slice(0,900);if(out.indexOf(__s)<0)out.push(__s);}
var __all=document.querySelectorAll('canvas'),__c=[];for(var __k=0;__k<__all.length;__k++){if(__all[__k].id!=='__iris_mirror')__c.push(__all[__k]);}if(__c.length){var __cs=[];for(var __j=0;__j<__c.length&&__j<4;__j++){var __b=__c[__j],__r=__b.getBoundingClientRect?__b.getBoundingClientRect():null;__cs.push(__r?(Math.round(__r.width)+'x'+Math.round(__r.height)):((__b.width||0)+'x'+(__b.height||0)));}var __fr=window.__irisFrames;var __fn=(typeof __fr==='number')?('，已渲染 '+__fr+' 帧'+(__fr<1?'（首帧尚未渲染）':'')):'';out.push('[画布] '+__c.length+' 个 canvas（显示 '+__cs.join(', ')+' / 视口 '+innerWidth+'x'+innerHeight+__fn+'；显示=视口为正常，不是重复画布）');}
var __v=document.querySelectorAll('svg');if(__v.length){out.push('[矢量图] '+__v.length+' 个 svg（页面用矢量图形绘制，文字快照为空不代表空页）');}
return JSON.stringify({title:document.title||'',url:location.href,lines:out.slice(0,1500)});
})()
""".trimIndent()

    fun click(id: Int) = """
(function(){
function all(root,o){var l=root.querySelectorAll('*');for(var i=0;i<l.length;i++){var e=l[i];if(e.shadowRoot)all(e.shadowRoot,o);o.push(e);}return o;}
var e=null,a=all(document,[]);
for(var i=0;i<a.length;i++){if(a[i].getAttribute('data-iris')==('$id')){e=a[i];break;}}
if(!e)return 'missing';
try{e.scrollIntoView({block:'center'});}catch(x){}
var r=e.getBoundingClientRect();var vw=window.innerWidth||1,vh=window.innerHeight||1;
var res='ok:'+Math.max(0,Math.min(1000,Math.round((r.left+r.width/2)/vw*1000)))+':'+Math.max(0,Math.min(1000,Math.round((r.top+r.height/2)/vh*1000)));
try{var ca=(e.closest&&e.closest('a[href]'))||(e.tagName=='A'?e:null);window.__irisClickHref=(ca&&/^https?:/i.test(ca.href||''))?ca.href:'';}catch(x){window.__irisClickHref='';}
if(e.tagName=='A'){if(e.target)e.removeAttribute('target');e.click();return res;}
var o={bubbles:true,cancelable:true,composed:true,view:window,clientX:r.left+r.width/2,clientY:r.top+r.height/2,button:0};
try{e.dispatchEvent(new PointerEvent('pointerdown',o));}catch(x){}
try{e.dispatchEvent(new MouseEvent('mousedown',o));}catch(x){}
try{e.dispatchEvent(new PointerEvent('pointerup',o));}catch(x){}
try{e.dispatchEvent(new MouseEvent('mouseup',o));}catch(x){}
// 3.7.49: 只发一次 click（之前再 dispatchEvent(MouseEvent click) + e.click() 会触发两次——
// 点赞这类 toggle 按钮被点两次等于没点）
try{e.click();}catch(x){}
return res;})()
""".trimIndent()

    /** 3.7.57: shared JS for submitting a comment/chat input: find the nearby 发布/提交/发送 button (including inside
     * Shadow DOM), click it once; if none is found (or hidden), fall back to Ctrl+Enter + Enter key events. */
    private const val SUBMIT_JS = """
function __irisAll2(root,o){var l=root.querySelectorAll('*');for(var i=0;i<l.length;i++){var e=l[i];if(e.shadowRoot)__irisAll2(e.shadowRoot,o);o.push(e);}return o;}
function __irisClean2(s){return (s||'').replace(/\s+/g,' ').trim();}
function __irisSearchSubmit(el){
  try{
    var tag=(el.tagName||'').toLowerCase();if(tag!='input'&&tag!='textarea'&&!el.isContentEditable&&el.getAttribute('role')!='textbox')return '';
    var f=el.form||(el.closest&&el.closest('form'));
    var hay=((typeof el.className=='string'?el.className:'')+' '+(el.id||'')+' '+(el.name||'')+' '+(el.getAttribute('placeholder')||'')+' '+(el.getAttribute('aria-label')||'')+' '+(f?((f.id||'')+' '+(typeof f.className=='string'?f.className:'')):'')).toLowerCase();
    var isSearch=(el.type=='search')||/search|搜索/.test(hay);
    if(!isSearch)return '';
    var q=(el.value!==undefined&&el.value!==null?el.value:(el.innerText||'')).replace(/\s+/g,' ').trim();
    if(!q)return '';
    var host=(location.hostname||'').toLowerCase();
    if(host==='bilibili.com'||host.endsWith('.bilibili.com')){
      location.href='https://search.bilibili.com/all?keyword='+encodeURIComponent(q)+'&from_source=web_search&search_source=5';
      return 'search:'+q;
    }
    if(f){try{if(f.requestSubmit)f.requestSubmit();else f.submit();return 'search:'+q;}catch(x){}}
    var p=el.parentElement;for(var up=0;up<4&&p;up++,p=p.parentElement){
      var bs=p.querySelectorAll('button,[type=submit],[role=button],div,svg');
      for(var i=0;i<bs.length;i++){var b=bs[i];var c=((typeof b.className=='string'?b.className:'')+' '+(b.getAttribute('aria-label')||'')+' '+(b.getAttribute('title')||'')+' '+(b.innerText||'')).toLowerCase();if(/search|搜索/.test(c)){try{b.click();}catch(x){} return 'search:'+q;}}
    }
  }catch(x){}
  return '';
}
function __irisSubmit2(el){
  if(!el)return 'noinput';
  var sr=__irisSearchSubmit(el);if(sr)return sr;
  function vis(e){try{var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}catch(x){return false;}}
  var er;try{er=el.getBoundingClientRect();}catch(x){er={left:0,top:0,width:0,height:0};}
  var ex=er.left+er.width/2,ey=er.top+er.height/2;
  var dm=false;
  try{var ed=el;for(var k=0;k<5&&ed;k++){var tx=((ed.getAttribute&&(ed.getAttribute('placeholder')||ed.getAttribute('aria-placeholder')||ed.getAttribute('aria-label')||ed.getAttribute('title')))||'')+' '+(typeof ed.className=='string'?ed.className:'')+' '+(ed.tagName||'');if(/弹幕|danmaku|dm-text|dm-input/i.test(tx)){dm=true;break;}ed=ed.parentElement||(ed.getRootNode&&ed.getRootNode().host)||null;}}catch(x){}
  var roots=[];try{var rr=el.getRootNode();while(rr){roots.push(rr);if(rr.host)rr=rr.host.getRootNode();else break;}}catch(x){}
  roots.push(document);
  var seen=[];var cands=[];
  for(var ri=0;ri<roots.length;ri++){var arr=[];try{arr=__irisAll2(roots[ri],[]);}catch(x){}
    for(var i=0;i<arr.length;i++){var e=arr[i];if(seen.indexOf(e)>=0)continue;seen.push(e);if(e===el||(e.contains&&e.contains(el)))continue;
      var txt=__irisClean2(e.innerText||e.textContent||'');var al=__irisClean2((e.getAttribute('aria-label')||'')+' '+(e.getAttribute('title')||''));var cls=(typeof e.className=='string'?e.className:'');
      var hay=(txt+' '+al+' '+cls).toLowerCase();var tl=txt.toLowerCase();
      var exact=/^(?:发布|发表|提交|发表评论|发布评论|发送|reply|post|publish|submit|send)(?![\s\S])/.test(tl);
      var fuzzy=/(发布|发表|提交|publish|submit|reply-btn|send-btn)/.test(hay);
      if(!exact&&!fuzzy)continue;
      if(/(取消|cancel|回复\s*ta|回复他|回复她|回复@)/.test(tl))continue;
      if(e.disabled||e.getAttribute('aria-disabled')=='true')continue;
      if(!vis(e))continue;
      var r=e.getBoundingClientRect();var dx=(r.left+r.width/2)-ex,dy=(r.top+r.height/2)-ey;var d=Math.sqrt(dx*dx+dy*dy);
      var wt=0;
      if(tl==='发送'){ if(dm){wt-=800;} else { var er1=null,er2=null;try{er1=e.getRootNode();er2=el.getRootNode();}catch(x){} if(er1!==er2)continue; if(d>250)continue; wt+=600; } }
      else if(tl==='发布'||tl==='发表'||tl==='提交'||tl==='发表评论'||tl==='发布评论'){ wt-=1000; }
      else { wt-=400; }
      if(d>900)continue;
      if(/comment|reply/.test(hay))wt-=200;
      var tag=(e.tagName||'').toLowerCase();var hasSr=e.shadowRoot?700:0;var isBtn=(tag=='button'||e.getAttribute('role')=='button'||/(btn|button|publish|submit|confirm)/i.test(hay))?-600:0;
      cands.push({e:e,s:wt+d+hasSr+isBtn+(r.width*r.height)/20000});
    }
  }
  if(cands.length){cands.sort(function(a,b){return a.s-b.s;});var btn=cands[0].e;
    try{btn.scrollIntoView({block:'center'});}catch(x){}
    var r=btn.getBoundingClientRect();var o={bubbles:true,cancelable:true,composed:true,view:window,clientX:r.left+r.width/2,clientY:r.top+r.height/2};
    try{btn.dispatchEvent(new PointerEvent('pointerdown',o));}catch(x){}
    try{btn.dispatchEvent(new MouseEvent('mousedown',o));}catch(x){}
    try{btn.dispatchEvent(new PointerEvent('pointerup',o));}catch(x){}
    try{btn.dispatchEvent(new MouseEvent('mouseup',o));}catch(x){}
    try{btn.click();}catch(x){}
    var nm=__irisClean2(btn.innerText||btn.getAttribute('aria-label')||'提交');
    return 'clicked:'+nm;
  }
  return __irisEnter2(el);
}
function __irisEnter2(el){
  try{el.focus&&el.focus();}catch(x){}
  var mk=function(ty,ctrl){var ev=new KeyboardEvent(ty,{key:'Enter',code:'Enter',keyCode:13,which:13,ctrlKey:!!ctrl,bubbles:true,cancelable:true,composed:true});try{Object.defineProperty(ev,'keyCode',{get:function(){return 13;}});Object.defineProperty(ev,'which',{get:function(){return 13;}});Object.defineProperty(ev,'charCode',{get:function(){return 13;}});}catch(x){}return ev;};
  var kd=mk('keydown',true);try{el.dispatchEvent(kd);}catch(x){} if(!kd.defaultPrevented){try{el.dispatchEvent(mk('keypress',true));}catch(x){}} try{el.dispatchEvent(mk('keyup',true));}catch(x){}
  var kd2=mk('keydown',false);try{el.dispatchEvent(kd2);}catch(x){} if(!kd2.defaultPrevented){try{el.dispatchEvent(mk('keypress',false));}catch(x){}} try{el.dispatchEvent(mk('keyup',false));}catch(x){}
  if(el.form){try{if(el.form.requestSubmit)el.form.requestSubmit();else el.form.submit();}catch(x){}}
  return 'enter';
}
"""

    fun type(id: Int, text: String, submit: Boolean): String {
        val lit = kotlinx.serialization.json.JsonPrimitive(text).toString()
        return """
(function(){
function all(root,o){var l=root.querySelectorAll('*');for(var i=0;i<l.length;i++){var e=l[i];if(e.shadowRoot)all(e.shadowRoot,o);o.push(e);}return o;}
var e=null,a=all(document,[]);
for(var i=0;i<a.length;i++){if(a[i].getAttribute('data-iris')==('$id')){e=a[i];break;}}
if(!e)return 'missing';
var t=$lit;
try{e.focus();}catch(x){}
if(e.isContentEditable||e.getAttribute('role')=='textbox'){
  try{var s=window.getSelection();var rg=document.createRange();rg.selectNodeContents(e);s.removeAllRanges();s.addRange(rg);}catch(x){}
  var ok=false;
  try{ok=document.execCommand('insertText',false,t);}catch(x){}
  if(!ok||((e.innerText||'').trim().length==0&&t.length>0)){
    e.textContent=t;
    try{e.dispatchEvent(new InputEvent('input',{bubbles:true,composed:true,inputType:'insertText',data:t}));}catch(x){e.dispatchEvent(new Event('input',{bubbles:true,composed:true}));}
  }
}else{
  var p=Object.getPrototypeOf(e);var d=Object.getOwnPropertyDescriptor(p,'value');
  if(d&&d.set)d.set.call(e,t);else e.value=t;
  e.dispatchEvent(new Event('input',{bubbles:true,composed:true}));e.dispatchEvent(new Event('change',{bubbles:true,composed:true}));
}
window.__irisLastType=('$id');
window.__irisLastEl=e;
return 'ok';})()
""".trimIndent()
    }

    /** 3.7.57: after type() — find and click the nearby 发布/提交 button (scrolling it into view), or keyboard fallback. */
    fun submitLast() = """
(function(){
$SUBMIT_JS
var el=window.__irisLastEl||null;
if(!el||!el.isConnected){
  el=null;
  if(window.__irisLastType){var a=__irisAll2(document,[]);for(var i=0;i<a.length;i++){if(a[i].getAttribute&&a[i].getAttribute('data-iris')==(''+window.__irisLastType)){el=a[i];break;}}}
}
if(!el){try{var ae=document.activeElement;while(ae&&ae.shadowRoot&&ae.shadowRoot.activeElement)ae=ae.shadowRoot.activeElement;if(ae&&ae!==document.body&&ae!==document.documentElement)el=ae;}catch(x){}}
return __irisSubmit2(el);})()
""".trimIndent()

    /** 3.7.57: is the text we just typed still sitting in the input? yes / no / gone(元素被重渲染了). */
    fun typeStillPresent() = """
(function(){
var el=window.__irisLastEl;
if(!el||!el.isConnected)return 'gone';
var t='';
try{if(el.isContentEditable||el.getAttribute('role')=='textbox')t=el.innerText||el.textContent||'';else t=el.value||'';}catch(x){t='';}
t=(t||'').replace(/\s+/g,' ').trim();
return t.length?'yes':'no';})()
""".trimIndent()

    /** 3.7.65: 把焦点放回上一次 type 的输入框（B站评论框得到 focus 才会展开底部工具栏并渲染「发布」按钮）。 */
    fun focusLastInput() = """
(function(){
function findLast(){
  var el=window.__irisLastEl||null;
  if(el&&el.isConnected)return el;
  if(window.__irisLastType){
    var a=[];(function all(root){var l=root.querySelectorAll('*');for(var i=0;i<l.length;i++){var e=l[i];if(e.shadowRoot)all(e.shadowRoot);a.push(e);}})(document);
    for(var i=0;i<a.length;i++){if(a[i].getAttribute&&a[i].getAttribute('data-iris')==(''+window.__irisLastType)){window.__irisLastEl=a[i];return a[i];}}
  }
  return null;
}
var el=findLast();if(!el)return 'noinput';
try{el.scrollIntoView({block:'center'});}catch(x){}
try{if(el.tagName!='INPUT'&&el.tagName!='TEXTAREA')el.click();}catch(x){}
try{el.focus();}catch(x){}
try{
  if(el.isContentEditable||el.getAttribute('role')=='textbox'){
    var s=window.getSelection();var rg=document.createRange();rg.selectNodeContents(el);rg.collapse(false);s.removeAllRanges();s.addRange(rg);
  }
}catch(x){}
try{el.dispatchEvent(new FocusEvent('focus',{bubbles:true}));}catch(x){}
try{el.dispatchEvent(new FocusEvent('focusin',{bubbles:true}));}catch(x){}
return 'ok';})()
""".trimIndent()

    /** 3.7.54: 在当前焦点/上一次输入的框上按键（默认 Enter）——B站评论输入后回车提交。3.7.57: Enter 先点旁边的发布按钮。 */
    fun press(key: String) = """
(function(){
$SUBMIT_JS
var k=${jsStr(key)};var map={Enter:13,Escape:27,Tab:9,Backspace:8,Space:32,ArrowDown:40,ArrowUp:38};var kc=map[k]||(k.length==1?k.toUpperCase().charCodeAt(0):0);
function __irisEditable(x){try{if(!x)return false;var tg=(x.tagName||'').toLowerCase();if(tg=='input'||tg=='textarea')return true;if(x.isContentEditable)return true;var r=x.getAttribute&&x.getAttribute('role');return r=='textbox';}catch(e){return false;}}
var el=null;try{var ae=document.activeElement;while(ae&&ae.shadowRoot&&ae.shadowRoot.activeElement)ae=ae.shadowRoot.activeElement;if(ae&&__irisEditable(ae))el=ae;}catch(x){}
if(!el&&window.__irisLastEl&&window.__irisLastEl.isConnected&&__irisEditable(window.__irisLastEl))el=window.__irisLastEl;
if(!el){try{var ae2=document.activeElement;while(ae2&&ae2.shadowRoot&&ae2.shadowRoot.activeElement)ae2=ae2.shadowRoot.activeElement;if(ae2&&ae2!==document.body&&ae2!==document.documentElement)el=ae2;}catch(x){}}
if(!el&&window.__irisLastType){var a=__irisAll2(document,[]);for(var i=0;i<a.length;i++){if(a[i].getAttribute&&a[i].getAttribute('data-iris')==(''+window.__irisLastType)){el=a[i];break;}}}
if(!el)return 'noinput';
if(k=='Enter')return __irisSubmit2(el);
try{el.focus&&el.focus();}catch(x){}
var mk=function(ty){var ev=new KeyboardEvent(ty,{key:k,code:k,keyCode:kc,which:kc,bubbles:true,cancelable:true,composed:true});try{Object.defineProperty(ev,'keyCode',{get:function(){return kc;}});Object.defineProperty(ev,'which',{get:function(){return kc;}});Object.defineProperty(ev,'charCode',{get:function(){return kc;}});}catch(x){}return ev;};
var kd=mk('keydown');el.dispatchEvent(kd);if(kd.defaultPrevented===false)el.dispatchEvent(mk('keypress'));el.dispatchEvent(mk('keyup'));
return 'ok';})()
""".trimIndent()

    private fun jsStr(s: String): String = kotlinx.serialization.json.JsonPrimitive(s).toString()

    /** 3.7.46: finds the smallest visible element whose label matches [text] and clicks it. 3.7.49: 含 Shadow DOM，且有纯文字兜底。 */
    fun clickText(text: String) = """
(function(){
var q=${jsStr(text)}.toLowerCase();
var SEL='a[href],button,[role=button],[role=link],[role=tab],[role=menuitem],[role=textbox],[onclick],[aria-label],[title],[class*="like"],[class*="btn"],[class*="button"],[class*="coin"],[class*="share"],[class*="fav"],[tabindex]';
function clean(s){return (s||'').replace(/\s+/g,' ').trim();}
// 3.7.56: 小模型会把快照里的「4294 (点赞（Q）)」改写成中文括号/漏空格，直接比字符串会找不到——去掉标点空格再比。
function norm(s){return clean(s).toLowerCase().replace(/[^a-z0-9\u4e00-\u9fa5]/g,'');}
function vis(e){return !!(e.offsetWidth||e.offsetHeight||e.getClientRects().length);}
function all(root,o){var l=root.querySelectorAll('*');for(var i=0;i<l.length;i++){var e=l[i];if(e.shadowRoot)all(e.shadowRoot,o);o.push(e);}return o;}
function lab(e){var t=clean(e.innerText||'');var x=clean((e.getAttribute('aria-label')||'')+' '+(e.getAttribute('title')||''));if(x&&t.toLowerCase().indexOf(x.toLowerCase())<0)t=(t?t+' ':'')+x;if(!t){var i=e.querySelector&&e.querySelector('img[alt]');if(i)t=clean(i.alt);}return t;}
var els=all(document,[]);
var nq=norm(q);
var best=null,bestScore=1e18;var blocked=false;
function nearDm(e){var r=e.getBoundingClientRect();var b=null,bd=1e18;all(document,[]).forEach(function(x){if(!x.matches)return;if(!x.matches('input,textarea,[contenteditable]:not([contenteditable="false"]),[role=textbox]'))return;if(!vis(x))return;var qq=x.getBoundingClientRect();if(qq.width>700||qq.height>300)return;var h=clean((x.getAttribute('placeholder')||'')+' '+(x.getAttribute('data-placeholder')||'')+' '+(x.getAttribute('aria-label')||'')+' '+(typeof x.className=='string'?x.className:''));var isDm=h.indexOf('弹幕')>=0||/danmaku|bpx-player-dm|dm-wrap|dm-input|dm-textarea/i.test(h);var dx=Math.max(0,Math.max(qq.left-r.right,r.left-qq.right));var dy=Math.max(0,Math.max(qq.top-r.bottom,r.top-qq.bottom));var d=dx*dx+dy*dy;if(d<bd){bd=d;b=x;}});if(!b||bd>90000)return false;var h2=clean((b.getAttribute('placeholder')||'')+' '+(b.getAttribute('data-placeholder')||'')+' '+(b.getAttribute('aria-label')||'')+' '+(typeof b.className=='string'?b.className:''));return h2.indexOf('弹幕')>=0||/danmaku|bpx-player-dm|dm-wrap|dm-input|dm-textarea/i.test(h2);}
function isCommentPage(){var has=false;all(document,[]).forEach(function(x){if(!x.matches)return;if(!vis(x))return;if(!x.matches('textarea,[contenteditable]:not([contenteditable="false"]),[role=textbox],input'))return;var s=clean((x.getAttribute('placeholder')||'')+' '+(x.getAttribute('data-placeholder')||'')+' '+(x.getAttribute('aria-label')||'')+' '+(x.getAttribute('aria-placeholder')||''));var c=x.className&&typeof x.className=='string'?x.className:'';var tag=x.tagName||'';if(s.indexOf('评论')>=0||/comment/i.test(c)||/COMMENT/i.test(tag))has=true;});return has;}
var commentPage=isCommentPage();
function badSend(e,l){return commentPage&&/^(发送|发布|提交|发表)$/.test(clean(l))&&nearDm(e);}
var wantApk=/apk|下载/.test(nq);
els.forEach(function(e){
  if(!vis(e))return;
  var l=lab(e);if(!l)return;
  var ll=norm(l);
  var isApk=(e.tagName=='A')&&/\.apk(?:[?#]|$)/i.test(e.getAttribute('href')||e.href||'');
  if(wantApk&&isApk){var ar=e.getBoundingClientRect();var aa=ar.width*ar.height;if(aa>0&&aa<300000){var as=(-1000)+ll.length*10+aa/10000;if(as<bestScore){bestScore=as;best=e;}}return;}
  if(!nq||ll.indexOf(nq)<0)return;
  if(ll.length>nq.length+24)return;
  if(badSend(e,l)){blocked=true;return;}
  var r=e.getBoundingClientRect();var area=r.width*r.height;
  if(area<=0||area>300000)return;
  var score=(ll===nq?0:500)+ll.length*10+area/10000;
  if(score<bestScore){bestScore=score;best=e;}
});
if(!best){
  els.forEach(function(e){
    if(!vis(e))return;
    var t=clean(e.innerText||'');if(!t)return;
    var tl=norm(t);
    if(!nq||(tl!==nq&&tl.indexOf(nq)!==0))return;
    if(tl.length>nq.length+12)return;
    if(badSend(e,t)){blocked=true;return;}
    var r=e.getBoundingClientRect();var area=r.width*r.height;
    if(area<=0||area>120000)return;
    var score=(tl===nq?0:300)+tl.length*10+area/10000;
    if(score<bestScore){bestScore=score;best=e;}
  });
}
if(!best){if(blocked)return 'blocked';return 'missing';}
var wrap=best.closest&&best.closest('a[href],button');if(wrap)best=wrap;
try{best.scrollIntoView({block:'center'});}catch(e){}
var r=best.getBoundingClientRect();var x=r.left+r.width/2,y=r.top+r.height/2;
var vw=window.innerWidth||1,vh=window.innerHeight||1;
var res='ok:'+Math.max(0,Math.min(1000,Math.round(x/vw*1000)))+':'+Math.max(0,Math.min(1000,Math.round(y/vh*1000)));
var o={bubbles:true,cancelable:true,composed:true,view:window,clientX:x,clientY:y,button:0};
try{window.__irisClickHref=(best.tagName=='A'&&/^https?:/i.test(best.href||''))?best.href:'';}catch(e){window.__irisClickHref='';}
if(best.tagName=='A'){try{best.removeAttribute('target');}catch(e){} if(/\.apk(?:[?#]|$)/i.test(best.href||'')){try{window.__irisApkHref=best.href;}catch(e){} return 'apk:'+res;} best.click();return res;}
try{best.dispatchEvent(new PointerEvent('pointerdown',o));}catch(e){}
try{best.dispatchEvent(new MouseEvent('mousedown',o));}catch(e){}
try{best.dispatchEvent(new PointerEvent('pointerup',o));}catch(e){}
try{best.dispatchEvent(new MouseEvent('mouseup',o));}catch(e){}
// 3.7.49: 只发一次 click（两次会把点赞/关注这种 toggle 抵消掉）
try{best.click();}catch(e){}
return res;})()
""".trimIndent()

    /** 3.7.46: scrolls one viewport (down/up/top/bottom). */
    fun scroll(direction: String) = """
(function(){var d=${jsStr(direction)}.toLowerCase();var h=window.innerHeight||800;
if(d=='up')window.scrollBy(0,-h);else if(d=='top')window.scrollTo(0,0);else if(d=='bottom')window.scrollTo(0,document.body.scrollHeight);else window.scrollBy(0,h);
return 'ok';})()
""".trimIndent()

    /** 3.7.46: finds an input/textarea by its placeholder/label/aria-label and returns its element id. 3.7.49: 含 Shadow DOM 与富文本评论框。 */
    fun findInput(label: String) = """
(function(){
var q=${jsStr(label)}.toLowerCase();
function clean(s){return (s||'').replace(/\s+/g,' ').trim();}
function vis(e){return !!(e.offsetWidth||e.offsetHeight||e.getClientRects().length);}
function all(root,o){var l=root.querySelectorAll('*');for(var i=0;i<l.length;i++){var e=l[i];if(e.shadowRoot)all(e.shadowRoot,o);o.push(e);}return o;}
var els=all(document,[]);
var best=null,bs=1e18;
els.forEach(function(e){
  if(!e.matches)return;
  if(!e.matches('input,textarea,[contenteditable]:not([contenteditable="false"]),[role=textbox]'))return;
  if(!vis(e))return;var ty=(e.type||'text').toLowerCase();if(ty=='hidden'||ty=='checkbox'||ty=='radio'||ty=='file')return;
  var l=clean(e.getAttribute('placeholder')||e.getAttribute('data-placeholder')||e.getAttribute('aria-placeholder')||e.getAttribute('aria-label')||e.getAttribute('name')||e.getAttribute('title')||'');
  if(!l){var lb=e.closest&&e.closest('label');if(lb)l=clean(lb.innerText||'');}
  if(!l||l.toLowerCase().indexOf(q)<0)return;
  var r=e.getBoundingClientRect();var s=l.length*10+r.width*r.height/10000;
  if(s<bs){bs=s;best=e;}
});
if(!best)return '';
var n=0;els.forEach(function(x){var v=parseInt(x.getAttribute&&x.getAttribute('data-iris'),10);if(v>n)n=v;});
n++;best.setAttribute('data-iris',n+'');return n+'';})()
""".trimIndent()

    /** evaluateJavascript hands back a JSON string literal holding our JSON object. */
    fun parseSnapshot(raw: String): PageSnapshot? = runCatching {
        val inner = json.parseToJsonElement(raw).jsonPrimitive.content
        val o = json.parseToJsonElement(inner).jsonObject
        PageSnapshot(
            o["title"]?.jsonPrimitive?.content.orEmpty(),
            o["url"]?.jsonPrimitive?.content.orEmpty(),
            o["lines"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        )
    }.getOrNull()
}
