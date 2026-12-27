package com.iris.localai.ui.chat

import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.ui.motion.IrisMotion
import com.iris.localai.ui.theme.LocalReduceMotion
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.iris.localai.ui.components.glassSurface
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisType
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** pure helpers of the 思考档位 bar (tested in V260Test). */
object ThinkLevelBar {
    /** 低 中 高 only — on / off stays the pill's tap (user: 点一下开、点一下关，长按只调档位). */
    const val SEGMENTS = 3
    const val SEGMENT_DP = 52
    const val HEIGHT_DP = 40
    const val GAP_DP = 8

    /** Level (1 低 .. 3 高) under the finger, [x] in px from the pill's left edge (the bar starts there too). */
    fun indexAt(x: Float, segmentPx: Float, count: Int = SEGMENTS): Int =
        if (segmentPx <= 0f || x < 0f) 1 else (x / segmentPx).toInt().coerceIn(0, count - 1) + 1

    /**
     * 3.6.5 第五包（RJ「长按之后前面再加一个可以关闭的选项」）：思考的档位条最前面多一格「关」。
     * 条上第 1 格 = 关，2..4 = 低 中 高。[barCurrent] 把开关 + 档位换成条上的格子；[barPick] 把格子换回来：0 = 关，1..3 = 档位。
     */
    fun barLabels(): List<String> = listOf(I18n.s(R.string.think_lv_off)) + labels()
    fun barCurrent(thinking: Boolean, level: Int): Int = if (thinking) current(thinking, level) + 1 else 1
    fun barPick(index: Int): Int = (index - 1).coerceIn(0, SEGMENTS)

    /** Level shown as current: the chosen one (中 when none), whether thinking is on or off. */
    @Suppress("UNUSED_PARAMETER")
    fun current(thinking: Boolean, level: Int): Int = if (level in 1..3) level else 2

    fun labels(): List<String> = listOf(
        I18n.s(R.string.think_lv_low),
        I18n.s(R.string.think_lv_mid),
        I18n.s(R.string.think_lv_high),
    )
}

private object Cancelled

/** 3.7.47: 档位条真实几何（窗口坐标 px）——由 [PopupPositionProvider] 在布局时写入，手势用它把手指位置换算成档位。 */
private class BarGeometry {
    var glassLeftPx = 0f
    var pillLeftPx = 0f
}

/** [x] = 手指窗口 x − 档位条左缘窗口 x；返回 1..[count]（贴近左边 = 1，超出右边 = count）。 */
internal fun levelAtBar(x: Float, segmentPx: Float, count: Int): Int =
    if (count <= 0 || segmentPx <= 0f) 1 else (x / segmentPx).toInt().coerceIn(0, count - 1) + 1

/**
 * 思考 pill: tap = on / off (as before); long-press opens 关 低 中 高 持续 above it, slide to choose,
 * release to apply ([onPick] gets 1..3, which also turns thinking on). 3.7.134: 末尾新增「持续」档，
 * 选中开启智能体持续模式（同时自动切到智能体）；切回其他档会关闭持续模式。
 */
@Composable
internal fun ThinkPill(
    text: String,
    thinking: Boolean,
    level: Int,
    enabled: Boolean,
    onClick: () -> Unit,
    onDisabledClick: () -> Unit,
    onPick: (Int) -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    modifier: Modifier = Modifier,
    showText: Boolean = true,
    continuous: Boolean = false,
    onContinuous: (Boolean) -> Unit = {},
) {
    val labels = ThinkLevelBar.barLabels() + I18n.s(R.string.think_lv_continuous)
    val continuousIndex = labels.size
    LevelPill(
        text, selected = thinking || continuous,
        current = if (continuous) continuousIndex else ThinkLevelBar.barCurrent(thinking, level),
        labels = labels,
        enabled = enabled, onClick = onClick, onDisabledClick = onDisabledClick,
        onPick = { i ->
            if (i >= continuousIndex) {
                if (!continuous) onContinuous(true)
            } else {
                if (continuous) onContinuous(false)
                val lv = ThinkLevelBar.barPick(i)
                if (lv == 0) { if (thinking) onClick() } // 滑到「关」= 关掉思考（已关就不动）
                else ThinkToggle.onRelease(true, lv)?.let(onPick)
            }
        }, icon = icon, modifier = modifier, showText = showText,
    )
}

/**
 * 3.2.0: one pill with a long-press 档位条 (思考 and 速度 share it). Tap = [onClick]; long-press shows
 * [labels] above the pill, slide to choose, release to apply ([onPick] gets 1..n). Releasing without
 * sliding only peeks. [bg] / [fg] override the pill colours (速度 tints white → blue by level).
 */
@Composable
internal fun LevelPill(
    text: String,
    selected: Boolean,
    current: Int,
    labels: List<String>,
    enabled: Boolean,
    onClick: () -> Unit,
    onDisabledClick: (() -> Unit)?,
    onPick: (Int) -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    modifier: Modifier = Modifier,
    toggle: Boolean = true,
    bg: androidx.compose.ui.graphics.Color? = null,
    fg: androidx.compose.ui.graphics.Color? = null,
    segmentDp: Int = ThinkLevelBar.SEGMENT_DP,
    moveSlopDp: Float = 8f,
    popupOriginX: Float = 0.15f,
    showText: Boolean = true,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val segPx = with(density) { segmentDp.dp.toPx() }
    val slopPx = with(density) { moveSlopDp.dp.toPx() }
    val count = labels.size
    val geo = remember { BarGeometry() }
    val marginPx = with(density) { com.iris.localai.ui.components.MenuGeometry.MARGIN.roundToPx() }
    val gapPx = with(density) { ThinkLevelBar.GAP_DP.dp.roundToPx() }
    val edgePx = with(density) { 8.dp.toPx() }
    // 3.7.47: 以前用 Popup(alignment = TopStart) 靠胶囊左缘对齐，但「观看」在屏幕右侧，档位条太宽会被系统窗口
    // 强行往左推（和手势里按胶囊左缘算的档位对不上 → 怎么滑都切不到全屏/关闭）。现在自己算位置：
    // 能左对齐就左对齐（思考）；放不下就右缘对齐胶囊右缘（观看），并把档位条真实左缘写进 geo 供手势换算。
    val provider = remember(segPx, count, marginPx, gapPx, edgePx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
            ): IntOffset {
                val contentW = popupContentSize.width - 2 * marginPx
                val contentH = popupContentSize.height - 2 * marginPx
                var glassLeft = anchorBounds.left
                if (glassLeft + contentW > windowSize.width - edgePx.toInt()) {
                    glassLeft = minOf(anchorBounds.right - contentW, windowSize.width - contentW - edgePx.toInt())
                }
                glassLeft = glassLeft.coerceAtLeast(edgePx.toInt())
                geo.glassLeftPx = glassLeft.toFloat()
                geo.pillLeftPx = anchorBounds.left.toFloat()
                return IntOffset(glassLeft - marginPx, anchorBounds.top - gapPx - contentH - marginPx)
            }
        }
    }
    var open by remember { mutableStateOf(false) }
    var sel by remember { mutableIntStateOf(0) }
    val cur by rememberUpdatedState(current)
    val en by rememberUpdatedState(enabled)
    val pick by rememberUpdatedState(onPick)
    val labelsNow by rememberUpdatedState(labels)

    Box(modifier) {
        // Beta4 r3：点按交给 ComposerPill 自己的点击（和旁边「智能体」「高速」同一套，之前自定义手势在部分机型上
        // 点按被吞掉、思考关不掉）；这里只在长按弹出档位条后跟踪滑动，松手时应用。
        ComposerPill(
            text, selected = selected, enabled = enabled, onClick = onClick, icon = icon,
            onDisabledClick = onDisabledClick, toggle = toggle, bg = bg, fg = fg, showText = showText,
            onLongClick = {
                sel = cur
                open = true
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            },
            modifier = Modifier.pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var moved = false
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (open) {
                            if (!moved && (abs(ch.position.x - down.position.x) > slopPx || abs(ch.position.y - down.position.y) > slopPx)) moved = true
                            if (moved) {
                                // 3.7.67: 之前 geo.glassLeftPx > 0 的分支只算了 i 却没赋给 sel，档位条永远停在初始档，按住滑不动。
                                val i = if (geo.glassLeftPx > 0f) {
                                    val winX = geo.pillLeftPx + ch.position.x
                                    levelAtBar(winX - geo.glassLeftPx, segPx, count)
                                } else {
                                    ThinkLevelBar.indexAt(ch.position.x, segPx, labelsNow.size)
                                }
                                if (i != sel) {
                                    sel = i
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }
                        if (!ch.pressed) break
                    }
                    if (open) {
                        open = false
                        // 没滑动就松手 = 只是看一眼，不改开关。
                        if (moved) pick(sel)
                    }
                }
            },
        )
        // same pop as IrisMenu (加模型 / 加角色 menus): fade + scale from the pill-side corner, Snappy in, Quick out.
        val shown = remember { androidx.compose.animation.core.MutableTransitionState(false) }
        shown.targetState = open
        if (shown.currentState || shown.targetState) {
            val reduce = LocalReduceMotion.current
            // transparent margin around the bar (as IrisMenu): the popup window no longer clips the
            // soft shadow into a hard square band; the offset compensates so the bar stays put.
            val m = marginPx
            val origin = androidx.compose.ui.graphics.TransformOrigin(popupOriginX, 1f)
            Popup(popupPositionProvider = provider) {
              androidx.compose.animation.AnimatedVisibility(
                visibleState = shown,
                enter = if (reduce) androidx.compose.animation.fadeIn(IrisMotion.Quick.float())
                else androidx.compose.animation.fadeIn(com.iris.localai.ui.motion.motionSpec(IrisMotion.FadeIn)) +
                    androidx.compose.animation.scaleIn(IrisMotion.Snappy.float(), initialScale = 0.86f, transformOrigin = origin),
                exit = if (reduce) androidx.compose.animation.fadeOut(IrisMotion.Quick.float())
                else androidx.compose.animation.fadeOut(com.iris.localai.ui.motion.motionSpec(IrisMotion.FadeOut)) +
                    androidx.compose.animation.scaleOut(IrisMotion.Quick.float(), targetScale = 0.92f, transformOrigin = origin),
              ) {
                val c = Iris.colors
                Box(Modifier.padding(com.iris.localai.ui.components.MenuGeometry.MARGIN)) {
                Row(
                    Modifier
                        .glassSurface(IrisRadius.full, com.iris.localai.ui.theme.IrisElevation.menu)
                        .height(ThinkLevelBar.HEIGHT_DP.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    labels.forEachIndexed { i, t ->
                        val on = i + 1 == sel
                        Box(
                            Modifier.width(segmentDp.dp).fillMaxHeight().padding(3.dp)
                                .clip(IrisRadius.pillShape)
                                .background(com.iris.localai.ui.motion.selectTint(if (on) c.accent else c.accent.copy(alpha = 0f))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(t, style = IrisType.labelSmall.copy(fontSize = IrisType.label.fontSize), color = com.iris.localai.ui.motion.selectTint(if (on) c.onAccent else c.text), maxLines = 1)
                        }
                    }
                }
                }
              }
            }
        }
    }
}
