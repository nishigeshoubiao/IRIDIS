package com.iris.localai.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material.icons.outlined.CropSquare
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.agent.web.BrowserWatch
import com.iris.localai.agent.web.IrisDownloads
import com.iris.localai.ui.browser.BrowserViewer
import com.iris.localai.ui.components.glassSurface
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisSpace
import com.iris.localai.ui.theme.IrisType
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * 3.7.45/3.7.46：「观看」胶囊（贴在「思考」旁边）。
 *  - 点按：打开 / 关闭小窗观看（实时看智能体在浏览器里操作）；
 *  - 长按：和「思考」一样弹出玻璃档位条，滑到「小窗观看 / 全屏观看 / 关闭浏览器」，松手应用；
 *  - 智能体正在操控浏览器、小窗或全屏浏览器页打开时高亮。
 */
@Composable
internal fun WatchPill(modifier: Modifier = Modifier, showText: Boolean = true) {
    val context = LocalContext.current
    val driving by BrowserWatch.driving.collectAsStateWithLifecycle()
    val mini by BrowserViewer.mini
    val full by BrowserViewer.full
    val current = when {
        full -> 2
        mini -> 1
        driving -> 3
        else -> 0
    }
    LevelPill(
        text = I18n.s(R.string.v3744_watch),
        selected = driving || mini || full,
        current = current,
        labels = listOf(
            I18n.s(R.string.v3744_watch_mini),
            I18n.s(R.string.v3744_watch_full),
            I18n.s(R.string.v3746_watch_close),
        ),
        enabled = true,
        onClick = { BrowserViewer.toggleMini() },
        onDisabledClick = null,
        onPick = { i ->
            when (i) {
                1 -> BrowserViewer.openMini()
                2 -> BrowserViewer.openFull()
                3 -> BrowserViewer.closeAll(context)
            }
        },
        icon = Icons.Outlined.Web,
        modifier = modifier,
        toggle = false,
        segmentDp = 100,
        moveSlopDp = 16f,
        popupOriginX = 0.85f,
        showText = showText,
    )
}

/**
 * 3.7.44：聊天页输入框上方的浏览器下载进度条（来自 [IrisDownloads.state]，真实字节数与百分比）。
 * 完成后停留几秒再自动收起；失败显示原因。
 */
@Composable
internal fun DownloadProgressBar(modifier: Modifier = Modifier) {
    val st by IrisDownloads.state.collectAsStateWithLifecycle()
    val c = Iris.colors
    LaunchedEffect(st.status) {
        if (st.status == IrisDownloads.Status.DONE || st.status == IrisDownloads.Status.FAILED) {
            delay(6000)
            IrisDownloads.reset()
        }
    }
    if (st.status == IrisDownloads.Status.IDLE) return
    fun human(bytes: Long): String = when {
        bytes < 0 -> "?"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / 1024.0 / 1024.0)
    }
    val running = st.status == IrisDownloads.Status.RUNNING
    val failed = st.status == IrisDownloads.Status.FAILED
    val tint = if (failed) c.danger else c.accent
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = IrisSpace.M, vertical = 4.dp)
            .glassSurface(IrisRadius.mediumShape, elevation = 0.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = when {
                    failed -> I18n.s(R.string.v3744_dl_failed)
                    running -> I18n.s(R.string.v3744_dl_running) + " " + st.name
                    else -> I18n.s(R.string.v3744_dl_done) + " " + st.name
                },
                style = IrisType.caption,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = when {
                    running && st.percent >= 0 -> "${st.percent}%  ${human(st.done)} / ${human(st.total)}"
                    running -> human(st.done)
                    else -> ""
                },
                style = IrisType.micro,
                color = c.textSecondary,
            )
        }
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(c.outline.copy(alpha = 0.35f))) {
            val frac = when {
                failed -> 1f
                st.status == IrisDownloads.Status.DONE -> 1f
                st.percent >= 0 -> st.percent / 100f
                else -> 0.3f
            }
            Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f)).height(4.dp).background(tint))
        }
        if (!running && st.message.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(st.message, style = IrisType.micro, color = if (failed) c.danger else c.textSecondary)
        }
    }
}
