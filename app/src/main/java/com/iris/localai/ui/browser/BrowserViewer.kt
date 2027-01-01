package com.iris.localai.ui.browser

import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.IrisApp
import com.iris.localai.R
import com.iris.localai.I18n
import com.iris.localai.ui.components.PressableIcon
import com.iris.localai.ui.components.glassSurface
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisType
import kotlin.math.roundToInt

/**
 * 3.7.44：智能体操控浏览器时的「观看」入口。
 *  - 小窗：聊天页上的可拖动悬浮窗，显示同一个 WebView 的实时画面；
 *  - 全屏：跳到「浏览器」页（Route.BROWSER）。
 * Composer 的「观看」胶囊、通知和快捷方式都走这里。
 */
object BrowserViewer {
    /** 小窗是否显示。 */
    val mini = androidx.compose.runtime.mutableStateOf(false)
    /** 3.7.46: 全屏浏览器页当前是否在前台（由 MainActivity 维护）。 */
    val full = androidx.compose.runtime.mutableStateOf(false)
    /** 一次性请求：跳到全屏浏览器页（MainActivity 收到后 push Route.BROWSER）。 */
    val fullRequest = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** 3.7.46: 一次性请求：关闭全屏浏览器页（MainActivity 收到后若在 Route.BROWSER 就 pop）。 */
    val closeRequest = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun openMini() { mini.value = true }
    fun closeMini() { mini.value = false }
    fun toggleMini() { mini.value = !mini.value }
    fun openFull() { mini.value = false; fullRequest.value = fullRequest.value + 1 }
    fun consumeFull() { fullRequest.value = 0 }
    fun consumeClose() { closeRequest.value = 0 }

    /**
     * 3.7.46: 彻底关闭浏览器（观看胶囊长按「关闭浏览器」）：
     * 收起小窗、退出全屏浏览器页、收起通知，并停止加载 / 清空当前页面。
     */
    fun closeAll(context: android.content.Context) {
        mini.value = false
        full.value = false
        closeRequest.value = closeRequest.value + 1
        com.iris.localai.agent.web.BrowserWatch.hide(context)
        runCatching {
            val app = context.applicationContext as? com.iris.localai.IrisApp ?: return@runCatching
            app.container.agent.browser.closeSession()
        }
    }
}

/**
 * 小窗观看：浮在当前页面之上的可拖动小窗。按小窗里的「放大」= 全屏，× = 关闭。
 * 直接复用 [com.iris.localai.agent.web.WebViewBrowser] 的单例 WebView（登录态、Cookie 都在）。
 */
@Composable
fun MiniBrowserWindow(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val browser = remember { (context.applicationContext as IrisApp).container.agent.browser }
    val st by browser.status.collectAsStateWithLifecycle()
    val c = Iris.colors
    val web = remember { browser.webView() }
    // 小窗离开组合（关闭 / 切全屏）时把 WebView 摘下来放回离屏布局，后面全屏页才能重新挂上。
    DisposableEffect(Unit) {
        onDispose {
            (web.parent as? ViewGroup)?.removeView(web)
            browser.layoutOffscreen(web)
        }
    }
    var off by remember { mutableStateOf(Offset.Zero) }
    Column(
        modifier
            .padding(top = 96.dp, end = 10.dp)
            .offset { IntOffset(off.x.roundToInt(), off.y.roundToInt()) }
            .width(210.dp)
            .height(320.dp)
            .background(c.surface),
    ) {
        // 拖动条 / 顶栏：只有这里拖动小窗，画面区域仍可点击滚动。
        Row(
            Modifier
                .fillMaxWidth()
                .background(c.surfaceVariant)
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        off = Offset(off.x + drag.x, off.y + drag.y)
                    }
                }
                .padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(I18n.s(R.string.v3743_watch_title), style = IrisType.caption, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (st.url.isNotBlank()) Text(st.url.substringAfter("://").take(32), style = IrisType.micro, color = c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            PressableIcon(Icons.Outlined.OpenInFull, I18n.s(R.string.v3744_watch_full), size = 30.dp, iconSize = 16.dp, tint = c.textSecondary, onClick = { BrowserViewer.openFull() })
            PressableIcon(Icons.Outlined.Close, I18n.s(R.string.v3746_watch_close), size = 30.dp, iconSize = 16.dp, tint = c.textSecondary, onClick = { BrowserViewer.closeMini() })
        }
        AndroidView(
            factory = {
                (web.parent as? ViewGroup)?.removeView(web)
                browser.refitWebView(web)
                browser.onBrowserShown(web)
                web
            },
            modifier = Modifier.fillMaxWidth().weight(1f).onSizeChanged { browser.refitWebView(web) },
        )
    }
}
