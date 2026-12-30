package com.iris.localai.ui.markdown

import com.iris.localai.I18n
import com.iris.localai.R

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.iris.localai.ui.components.IrisButton
import com.iris.localai.ui.components.IrisButtonStyle
import com.iris.localai.ui.components.PressableIcon
import com.iris.localai.ui.icons.IrisIcons
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisFontSize
import com.iris.localai.ui.theme.IrisRadius
import kotlinx.coroutines.delay
import java.io.ByteArrayInputStream

/**
 * 3.7.27：DSH-Genui（lhuans/dsh-genui）输出的 ```schemaJson 组件树 → 原生对话内可交互卡片。
 *
 * 插件本身在模型侧已经生效（装的是 lhuans/dsh-genui，输出 OpenTiny schemaJson），3.7.26 的原生
 * 对话只把它当普通代码块显示。这里用插件自带的 6MB 自包含运行时（assets/dsh-genui-runtime.js，
 * 内含 Vue3 + OpenTiny TinyVue + TinyHuicharts）在沙箱 WebView 里把 <dsh-genui-card> 真正画出来：
 *  - 只允许同源运行时脚本与内联样式；禁止文件访问、网络与外链导航；
 *  - 表单/按钮触发的 continueChat 通过 JS bridge 回调到原生对话（文本继续发给 DSH 插件）；
 *  - 卡片高度跟随内容并随聊天列表滚动按需创建/销毁 WebView。
 */
internal object GenuiBlocks {
    private val XML_TAG = Regex("<schemaJson>\\s*\\n?([\\s\\S]*?)</schemaJson>", RegexOption.IGNORE_CASE)

    /** 插件同时支持 <schemaJson>…</schemaJson> 标签形式；解析成 fenced 块，让原生渲染器统一识别。 */
    fun normalizeXmlTags(text: String): String {
        if (!text.contains("<schemaJson>", ignoreCase = true)) return text
        return XML_TAG.replace(text) { m -> "\n```schemaJson\n" + m.groupValues[1].trim() + "\n```\n" }
    }

    /** 仅识别闭合的 schemaJson 代码块（流式未闭合时仍按普通代码块显示）。 */
    fun isSchemaJson(block: MdBlock.Code): Boolean {
        if (!block.closed) return false
        val lang = block.language.trim().lowercase()
        if (lang != "schemajson" && lang != "schema-json" && lang != "genui") return false
        val t = block.code.trim()
        return t.startsWith("{") && (t.contains("\"componentName\"") || t.contains("\"children\""))
    }
}

/** 模型输出的 schemaJson 语法损坏且无法自动修复时的兜底卡片：不再显示「[显示异常]」，给源码和重试按钮。 */
@Composable
internal fun GenuiBroken(onSend: (String) -> Unit, fallback: @Composable () -> Unit) {
    val c = Iris.colors
    val shape = IrisRadius.mediumShape
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surfaceVariant)
            .border(IrisDimens.hairline, c.outline, shape)
            .padding(IrisDimens.space12),
        verticalArrangement = Arrangement.spacedBy(IrisDimens.space8),
    ) {
        Text(I18n.s(R.string.v3755_genui_invalid_title), style = com.iris.localai.ui.theme.IrisType.row, color = c.text)
        Text(I18n.s(R.string.v3755_genui_invalid_desc), style = com.iris.localai.ui.theme.IrisType.secondary, color = c.textSecondary)
        IrisButton(I18n.s(R.string.v3755_genui_regenerate), {
            onSend("上一张 GenUI 卡片 JSON 格式不完整，无法渲染。请重新输出一个严格合法、括号和引号完整闭合的 schemaJson 代码块：根节点 Page，state/methods 紧跟 componentName，children 直接放在组件节点下而不是 props 里，p/h2/h3 的文字放 children，JSExpression 的 value 必须是双引号字符串；展示看板时不要写 JS 函数。只输出这个代码块。")
        }, style = IrisButtonStyle.Tonal, compact = true)
    }
    fallback()
}

@Composable
internal fun GenuiCard(source: String, onSend: (String) -> Unit, fallback: @Composable () -> Unit) {
    val c = Iris.colors
    val clipboard = LocalClipboardManager.current
    var showSource by remember(source) { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var crashed by remember(source) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    val bg = remember(c.codeBackground) { hex(c.codeBackground) }
    val fg = remember(c.text) { hex(c.text) }
    val doc = remember(source, c.isDark, bg, fg) { genuiDocument(source, c.isDark, bg, fg) }
    val shape = IrisRadius.mediumShape
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.codeBackground)
            .border(IrisDimens.hairline, c.outline, shape),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = IrisDimens.space12, end = IrisDimens.space4, top = IrisDimens.space2, bottom = IrisDimens.space2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(IrisIcons.Plug, null, tint = c.textTertiary, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(IrisDimens.space6))
            Text(I18n.s(R.string.v3755_genui_label), color = c.textTertiary, fontSize = IrisFontSize.XS, modifier = Modifier.weight(1f))
            GenuiAction(IrisIcons.Code, I18n.s(if (showSource) R.string.v3755_genui_preview else R.string.v3755_genui_source)) { showSource = !showSource }
            GenuiAction(IrisIcons.Copy, I18n.s(if (copied) R.string.v3755_genui_copied else R.string.v3755_genui_copy)) {
                clipboard.setText(AnnotatedString(source)); copied = true
            }
        }
        if (showSource) {
            Box(
                Modifier.fillMaxWidth().heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())
                    .padding(start = IrisDimens.space12, end = IrisDimens.space12, bottom = IrisDimens.space12),
            ) {
                Text(source, fontFamily = FontFamily.Monospace, fontSize = IrisFontSize.XS, lineHeight = 20.sp, color = c.text, softWrap = false)
            }
        } else if (crashed) {
            fallback()
        } else {
            GenuiWeb(doc = doc, onSend = onSend, onGone = { crashed = true })
        }
    }
}

@Composable
private fun GenuiAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    val c = Iris.colors
    Row(
        Modifier.clip(IrisRadius.smallShape).clickable(onClick = onClick).padding(horizontal = IrisDimens.space8, vertical = IrisDimens.space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = c.textSecondary, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(IrisDimens.space4))
        Text(label, color = c.textSecondary, fontSize = IrisFontSize.XS)
    }
}

@Composable
private fun GenuiWeb(doc: String, onSend: (String) -> Unit, onGone: () -> Unit) {
    val c = Iris.colors
    var visible by remember(doc) { mutableStateOf(false) }
    var contentHeight by remember(doc) { mutableIntStateOf(0) }
    // 3.7.192：NPU 预填充内存紧张时释放 GenUI 沙箱 WebView，显示可点按重载的占位。
    val releaseGen by com.iris.localai.util.WebViewMemoryGate.generation.collectAsState()
    var released by remember(doc) { mutableStateOf(false) }
    var handledRelease by remember(doc) { mutableIntStateOf(releaseGen) }
    LaunchedEffect(releaseGen) {
        if (releaseGen != handledRelease) {
            handledRelease = releaseGen
            if (visible) released = true
        }
    }
    val h = if (contentHeight > 0) contentHeight.dp.coerceIn(96.dp, 2200.dp) else 220.dp
    val sendState = rememberUpdatedState(onSend)
    Box(
        Modifier.fillMaxWidth().height(h)
            .onGloballyPositioned { visible = it.boundsInWindow().height > 0f },
    ) {
        if (released) {
            Box(
                Modifier.fillMaxSize().clickable { released = false },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    I18n.s(R.string.v3792_preview_released),
                    color = c.textTertiary,
                    fontSize = IrisFontSize.XS,
                )
            }
        } else if (visible) {
            key(doc) {
                AndroidView(
                    factory = { ctx ->
                        genuiWebView(ctx, onHeight = { if (it != contentHeight) contentHeight = it }, onSend = { sendState.value(it) }, onGone = onGone)
                            .also { it.loadGenuiWhenSized(doc) }
                    },
                    onRelease = { destroyGenuiWebView(it) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else if (contentHeight <= 0) {
            Text(I18n.s(R.string.v3755_genui_label), color = c.textTertiary, fontSize = IrisFontSize.XS, modifier = Modifier.align(Alignment.Center))
        }
    }
}

private fun hex(color: androidx.compose.ui.graphics.Color): String =
    String.format("#%06X", 0xFFFFFF and color.toArgb())

private fun genuiDocument(source: String, dark: Boolean, background: String, foreground: String): String {
    val b64 = Base64.encodeToString(source.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val bodyAttr = if (dark) " data-ds-dark-theme" else ""
    return """<!DOCTYPE html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self' 'unsafe-inline' 'unsafe-eval'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; media-src data: blob:; worker-src blob:; connect-src 'none'">
<style>
html,body{margin:0;padding:0;background:transparent;overflow-x:hidden;}
body{background:${background};color:${foreground};font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Noto Sans SC","Microsoft YaHei",sans-serif;-webkit-text-size-adjust:100%;}
dsh-genui-card{display:block;width:100%;box-sizing:border-box;}
</style>
<script type="module" src="./dsh-genui-runtime.js"></script>
</head><body${bodyAttr}>
<dsh-genui-card id="card"></dsh-genui-card>
<script type="module">
(function(){
  var B64 = "$b64";
  function decode(b){
    var bin = atob(b);
    var arr = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
    return new TextDecoder().decode(arr);
  }
  function reportHeight(){
    try {
      var h = Math.ceil(document.documentElement.scrollHeight || document.body.scrollHeight || 0);
      if (h > 0 && window.IrisGenui) window.IrisGenui.reportHeight(h);
    } catch (e) {}
  }
  function reportError(msg){
    try { if (window.IrisGenui) window.IrisGenui.reportError(String(msg || 'render error')); } catch (e) {}
  }
  window.addEventListener('error', function(e){ reportError(e && (e.message || e.error || 'script error')); });
  var booted = false;
  setTimeout(function(){
    if (!booted) reportError('GenUI 渲染器加载超时');
  }, 12000);
  async function boot(){
    try {
      await customElements.whenDefined('dsh-genui-card');
      var el = document.getElementById('card');
      el.customActions = {
        continueChat: {
          name: 'continueChat',
          description: 'Continue the conversation with the current form or action values',
          execute: function(params, context){
            var msg = (params && typeof params === 'object' && params.message != null) ? String(params.message) : '';
            if (!msg.trim()) return;
            var st = '{}';
            try { st = JSON.stringify((context && context.state) || {}); } catch (e) {}
            try { if (window.IrisGenui) window.IrisGenui.postMessage(msg + '，相关参数为：' + st); } catch (e) {}
          }
        }
      };
      el.content = decode(B64);
      el.generating = false;
      el.isJsonComplete = true;
      try {
        if (window.ResizeObserver) {
          var ro = new ResizeObserver(function(){ requestAnimationFrame(reportHeight); });
          ro.observe(document.body);
          ro.observe(el);
        }
      } catch (e) {}
      window.addEventListener('resize', function(){ requestAnimationFrame(reportHeight); });
      reportHeight();
      setTimeout(reportHeight, 200);
      setTimeout(reportHeight, 600);
      setTimeout(reportHeight, 1400);
      setTimeout(reportHeight, 2600);
      booted = true;
    } catch (e) {
      reportError(e && (e.message || e));
    }
  }
  boot();
})();
</script></body></html>"""
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
private fun genuiWebView(
    ctx: Context,
    onHeight: (Int) -> Unit,
    onSend: (String) -> Unit,
    onGone: () -> Unit,
): WebView = WebView(ctx).apply {
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    setBackgroundColor(Color.TRANSPARENT)
    settings.apply {
        javaScriptEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        domStorageEnabled = false
        databaseEnabled = false
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        setGeolocationEnabled(false)
        blockNetworkImage = false
        mediaPlaybackRequiresUserGesture = true
        cacheMode = WebSettings.LOAD_NO_CACHE
        builtInZoomControls = false
        displayZoomControls = false
        setSupportZoom(false)
        textZoom = 100
    }
    isVerticalScrollBarEnabled = false
    isHorizontalScrollBarEnabled = false
    overScrollMode = android.view.View.OVER_SCROLL_NEVER
    val handler = Handler(Looper.getMainLooper())
    addJavascriptInterface(object {
        @JavascriptInterface
        fun reportHeight(h: Int) {
            handler.post { onHeight(h.coerceIn(0, 8000)) }
        }
        @JavascriptInterface
        fun postMessage(msg: String) {
            handler.post { onSend(msg) }
        }
        @JavascriptInterface
        fun reportError(msg: String) {
            handler.post { onGone() }
        }
    }, "IrisGenui")
    webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            if (url == ThreeAssets.BASE + "dsh-genui-runtime.js" || url == ThreeAssets.BASE + "dsh-genui-runtime.js?") {
                return runCatching {
                    WebResourceResponse(
                        ThreeAssets.MIME, "utf-8", 200, "OK", ThreeAssets.HEADERS,
                        view.context.assets.open("dsh-genui-runtime.js"),
                    )
                }.getOrElse { blockedGenui() }
            }
            if (url.startsWith("data:") || url.startsWith("blob:")) return null
            return blockedGenui()
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
            onGone()
            return true
        }
    }
}

private fun blockedGenui() = WebResourceResponse(
    "text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)),
)

/** 等 WebView 真正有宽高再 loadDataWithBaseURL，避免首帧 width=0 时图表/布局按 0 宽度算错。 */
private fun WebView.loadGenuiWhenSized(doc: String) {
    var loaded = false
    addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
        val w = r - l
        val h = b - t
        if (w <= 0 || h <= 0) return@addOnLayoutChangeListener
        val web = v as WebView
        if (!loaded) {
            loaded = true
            web.post { web.loadDataWithBaseURL(ThreeAssets.BASE, doc, "text/html", "utf-8", null) }
        }
    }
}

private fun destroyGenuiWebView(web: WebView) {
    runCatching {
        web.stopLoading()
        web.removeJavascriptInterface("IrisGenui")
        web.handler?.removeCallbacksAndMessages(null)
        web.destroy()
    }
}