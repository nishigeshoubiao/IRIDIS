package com.iris.localai.ui.chat

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.ui.components.glassSurface
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisType
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 3.7.89：任务运行时的圆形「息屏」悬浮按钮。
 * 3.7.93：支持上下任意拖动并记住纵向位置；横向拖动后松手自动吸附到较近的屏幕左右边缘。
 */
@Composable
fun ScreenOffEdgeButton(onClick: () -> Unit) {
    val c = Iris.colors
    var leftSide by rememberSaveable { mutableStateOf(false) }
    // 纵向位置按可用行程的比例保存（0 = 顶部，1 = 底部），默认居中。
    var yFrac by rememberSaveable { mutableFloatStateOf(0.5f) }
    var dragDx by remember { mutableFloatStateOf(0f) }
    var dragDy by remember { mutableFloatStateOf(0f) }
    val currentOnClick by rememberUpdatedState(onClick)
    val desc = I18n.s(R.string.b389_sleep_button)
    val density = LocalDensity.current
    val btnPx = with(density) { 54.dp.toPx() }
    val edgePx = with(density) { 6.dp.toPx() }
    BoxWithConstraints(Modifier.fillMaxSize().zIndex(20f)) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val heightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val maxX = (widthPx - btnPx - edgePx).coerceAtLeast(edgePx)
        val baseX = if (leftSide) edgePx else maxX
        val minY = edgePx
        val maxY = (heightPx - btnPx - edgePx).coerceAtLeast(minY)
        val baseY = (minY + (maxY - minY) * yFrac.coerceIn(0f, 1f))
        Box(
            Modifier
                .offset {
                    IntOffset(
                        (baseX + dragDx).coerceIn(0f, (widthPx - btnPx).coerceAtLeast(0f)).roundToInt(),
                        (baseY + dragDy).coerceIn(minY, maxY).roundToInt(),
                    )
                }
                .size(54.dp)
                // 3.7.94：按钮自己处理触摸并立刻消费按下事件，避免竖向拖动被背后的聊天列表滚动抢走导致只能左右移。
                .pointerInput(leftSide, widthPx, heightPx, yFrac) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var totalX = 0f
                        var totalY = 0f
                        var dragging = false
                        val slop = viewConfiguration.touchSlop
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val delta = change.positionChange()
                            totalX += delta.x
                            totalY += delta.y
                            if (!dragging && hypot(totalX, totalY) > slop) dragging = true
                            if (dragging) {
                                dragDx = totalX
                                dragDy = totalY
                                change.consume()
                            }
                        }
                        if (dragging) {
                            val x = baseX + totalX
                            if (abs(totalX) > widthPx * 0.12f) leftSide = x < widthPx / 2f
                            val span = maxY - minY
                            if (span > 0f) yFrac = ((baseY + totalY).coerceIn(minY, maxY) - minY) / span
                        } else {
                            currentOnClick()
                        }
                        dragDx = 0f
                        dragDy = 0f
                    }
                }
                .glassSurface(CircleShape)
                .semantics {
                    role = Role.Button
                    contentDescription = desc
                    onClick(label = desc) { currentOnClick(); true }
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Outlined.DarkMode, contentDescription = null, tint = c.text, modifier = Modifier.size(19.dp))
                Text(
                    desc,
                    style = IrisType.labelSmall.copy(fontSize = 9.sp, lineHeight = 10.sp),
                    color = c.textSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 应用内「假息屏」：纯黑铺满 + 系统栏隐藏 + 亮度压到 0 + FLAG_KEEP_SCREEN_ON，
 * 不暂停 Activity/ViewModel，所以模型/智能体继续跑；点屏幕任意位置亮屏恢复。
 */
@Composable
fun ScreenOffCurtain(onWake: () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull()
    }
    var hint by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(2600)
        hint = false
    }
    DisposableEffect(activity) {
        val w = activity?.window
        val ctl = w?.let { WindowInsetsControllerCompat(it, it.decorView) }
        val oldBrightness = w?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (w != null) {
            val attrs = w.attributes
            attrs.screenBrightness = 0f
            w.attributes = attrs
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        ctl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            ctl?.show(WindowInsetsCompat.Type.systemBars())
            if (w != null) {
                w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val attrs = w.attributes
                attrs.screenBrightness = oldBrightness
                w.attributes = attrs
            }
        }
    }
    BackHandler(onBack = onWake)
    Box(
        Modifier
            .fillMaxSize()
            .zIndex(100f)
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = I18n.s(R.string.b389_sleep_running),
                onClick = onWake,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (hint) {
            Text(
                I18n.s(R.string.b389_sleep_running),
                style = IrisType.secondary,
                color = Color(0xFF303030),
                textAlign = TextAlign.Center,
            )
        }
    }
}
