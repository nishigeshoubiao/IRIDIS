package com.iris.localai.ui.agent

import com.iris.localai.I18n
import com.iris.localai.ui.theme.glyph
import com.iris.localai.R
import com.iris.localai.ui.feedback.FeedbackEvent
import com.iris.localai.ui.theme.IrisSpace
import com.iris.localai.ui.theme.IrisDimens
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.iris.localai.agent.tools.Plan
import com.iris.localai.agent.tools.PlanStatus
import com.iris.localai.ui.components.PressableIcon
import com.iris.localai.ui.glass.GlassBackdrop
import com.iris.localai.ui.glass.GlassStyle
import com.iris.localai.ui.glass.glass
import com.iris.localai.ui.motion.IrisMotion
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisType

/**
 * 计划卡片: the conversation's plan above the composer — one line (计划 · 2/5 · 当前步骤)
 * that opens into a vertical flow: a node per step joined by a line, the current one breathing,
 * finished ones drawing their check. Finishing the whole plan gives a success haptic.
 */
@Composable
fun PlanCard(
    plan: Plan?, backdrop: GlassBackdrop, onClear: () -> Unit, modifier: Modifier = Modifier,
    /** 3.7.142：可从外部控制展开（点上方计划胶囊放大显示）；null 时沿用卡片内部点击切换。 */
    expanded: Boolean? = null, onExpandedChange: ((Boolean) -> Unit)? = null,
) {
    AnimatedVisibility(plan != null && plan.steps.isNotEmpty(), enter = IrisMotion.expand(), exit = IrisMotion.collapse(), modifier = modifier) {
        val p = plan ?: return@AnimatedVisibility
        val c = Iris.colors
        val haptic = com.iris.localai.ui.feedback.rememberIrisFeedback()
        var openState by rememberSaveable { mutableStateOf(false) }
        val open = expanded ?: openState
        val setOpen: (Boolean) -> Unit = { v -> if (onExpandedChange != null) onExpandedChange(v) else openState = v }
        val turn by animateFloatAsState(if (open) 180f else 0f, IrisMotion.Snappy.float(), label = "planChevron")
        // 3.7.182：计划数字和进度只按已完成的步骤累加（开工显示 0/3，完成第一阶段才变 1/3），
        // 当前正在做哪一步由「当前制作：…」单独显示，不再把进行中的步骤提前算进去。
        val shownStep = p.done
        val progress by animateFloatAsState(if (p.steps.isEmpty()) 0f else shownStep.toFloat() / p.steps.size, IrisMotion.Gentle.float(), label = "planProgress")
        var lastDone by remember { mutableStateOf(p.done) }
        LaunchedEffect(p.done, p.finished) {
            if (p.done > lastDone) haptic.perform(FeedbackEvent.STEP_DONE)
            lastDone = p.done
        }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(bottom = IrisDimens.space6)
                .glass(backdrop, IrisRadius.mediumShape, GlassStyle(tint = c.glassTintOpaque))
                .clip(IrisRadius.mediumShape),
        ) {
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = if (open) I18n.s(R.string.agent_f31259) else I18n.s(R.string.agent_8ef0f6)) { setOpen(!open) }
                    .padding(start = IrisDimens.space12, end = IrisDimens.space4, top = IrisDimens.space4, bottom = IrisDimens.space4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProgressRing(progress, done = p.finished, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(IrisDimens.space8))
                Text(
                    if (p.finished) I18n.s(R.string.agent_bb6f66, p.steps.size) else I18n.s(R.string.agent_678b16, shownStep, p.steps.size),
                    style = IrisType.labelSmall, color = if (p.finished) c.success else c.text, maxLines = 1,
                )
                val cur = p.current
                Text(
                    if (!p.finished && cur >= 0) " · " + I18n.s(R.string.agent_current_step, p.steps[cur].text)
                    else if (p.title.isNotBlank()) " · " + p.title else "",
                    style = IrisType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Outlined.KeyboardArrowDown, null, tint = c.glyph, modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = turn })
                PressableIcon(Icons.Outlined.Close, I18n.s(R.string.agent_ed1da1), size = 40.dp, iconSize = IrisDimens.space16, tint = c.textTertiary, onClick = onClear)
            }
            // 3.7.123：总任务进度条——每完成一个阶段就前进一格。
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = IrisDimens.space12)
                    .padding(bottom = IrisDimens.space6)
                    .height(4.dp)
                    .clip(IrisRadius.pillShape)
                    .background(c.outline.copy(alpha = 0.5f)),
            ) {
                Box(
                    Modifier.fillMaxWidth(progress.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .clip(IrisRadius.pillShape)
                        .background(if (p.finished) c.success else c.accent),
                )
            }
            AnimatedVisibility(open, enter = IrisMotion.expand(), exit = IrisMotion.collapse()) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())
                        .padding(start = IrisDimens.space12, end = IrisDimens.space12, bottom = IrisSpace.S),
                ) {
                    if (p.title.isNotBlank()) Text(p.title, style = IrisType.caption, color = c.textTertiary, modifier = Modifier.padding(bottom = IrisDimens.space6))
                    p.steps.forEachIndexed { i, st -> FlowNode(i + 1, st.text, st.status, first = i == 0, last = i == p.steps.lastIndex) }
                }
            }
        }
    }
}

/**
 * 3.7.142：输入框上方「第 N 轮」旁边的小计划胶囊：只显示进度环 + 计划 x/y，点一下把完整计划卡放大显示。
 */
@Composable
fun PlanChip(plan: Plan?, backdrop: GlassBackdrop, expanded: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (plan == null || plan.steps.isEmpty()) return
    val c = Iris.colors
    // 3.7.182：小胶囊也只显示已完成步骤数，未完成不加。
    val shownStep = plan.done
    val progress by animateFloatAsState(if (plan.steps.isEmpty()) 0f else shownStep.toFloat() / plan.steps.size, IrisMotion.Gentle.float(), label = "planChipProgress")
    val turn by animateFloatAsState(if (expanded) 180f else 0f, IrisMotion.Snappy.float(), label = "planChipChevron")
    val shape = IrisRadius.pillShape
    Row(
        modifier
            .clip(shape)
            .background(c.surface)
            .border(IrisDimens.hairline + 0.1.dp, c.outline.copy(alpha = 0.55f), shape)
            .clickable(onClickLabel = if (expanded) I18n.s(R.string.agent_f31259) else I18n.s(R.string.agent_8ef0f6), onClick = onClick)
            .heightIn(min = 28.dp)
            .padding(start = 6.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProgressRing(progress, done = plan.finished, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(
            if (plan.finished) I18n.s(R.string.agent_bb6f66, plan.steps.size) else I18n.s(R.string.agent_678b16, shownStep, plan.steps.size),
            style = IrisType.labelSmall, color = if (plan.finished) c.success else c.text, maxLines = 1, softWrap = false,
        )
        Icon(Icons.Outlined.KeyboardArrowDown, null, tint = c.glyph, modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = 180f - turn })
    }
}

@Composable
internal fun FlowNode(n: Int, text: String, status: PlanStatus, first: Boolean, last: Boolean) {
    val c = Iris.colors
    val color by animateColorAsState(
        when (status) { PlanStatus.DONE -> c.success; PlanStatus.DOING -> c.accent; PlanStatus.SKIPPED -> c.textTertiary; PlanStatus.TODO -> c.outline },
        IrisMotion.Color.spec(), label = "nodeColor",
    )
    val check by animateFloatAsState(if (status == PlanStatus.DONE) 1f else 0f, IrisMotion.Gentle.float(), label = "nodeCheck")
    // 3.7.181：正在做的步骤显示旋转圆环（不点亮实心点），只有真正完成才点亮并画对勾。
    val spin by rememberInfiniteTransition(label = "nodeSpin").animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(600, easing = LinearEasing)), label = "nodeSpinAngle",
    )
    val lineDone = c.success.copy(alpha = 0.6f)
    val lineTodo = c.outline
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.Top) {
        Box(Modifier.width(22.dp).fillMaxHeight()) {
            // The connecting line: above to the previous node, below to the next.
            Canvas(Modifier.fillMaxWidth().fillMaxHeight()) {
                val x = size.width / 2
                val cy = 11.dp.toPx()
                if (!first) drawLine(if (status == PlanStatus.TODO) lineTodo else lineDone, Offset(x, 0f), Offset(x, cy - 7.dp.toPx()), 1.5.dp.toPx())
                if (!last) drawLine(if (status == PlanStatus.DONE || status == PlanStatus.SKIPPED) lineDone else lineTodo, Offset(x, cy + 7.dp.toPx()), Offset(x, size.height), 1.5.dp.toPx())
            }
            Box(Modifier.align(Alignment.TopCenter).padding(top = IrisDimens.space4).size(17.dp)) {
                Canvas(Modifier.fillMaxWidth().fillMaxHeight().graphicsLayer { rotationZ = if (status == PlanStatus.DOING) spin else 0f }) {
                    val r = size.minDimension / 2
                    val w = 2.1.dp.toPx()
                    when (status) {
                        PlanStatus.DONE -> drawCircle(color, r)
                        PlanStatus.DOING -> {
                            // 3.7.183：更明显的转圈——淡底环 + 约 1/4 圈粗亮弧，快速旋转，绝不画实心点。
                            drawCircle(color.copy(alpha = 0.16f), r - w / 2, style = Stroke(w * 0.8f))
                            drawArc(color, startAngle = -90f, sweepAngle = 90f, useCenter = false,
                                style = Stroke(w * 1.25f, cap = StrokeCap.Round),
                                topLeft = Offset(w / 2, w / 2),
                                size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w))
                        }
                        else -> drawCircle(color, r - 1.dp.toPx(), style = Stroke(1.6.dp.toPx()))
                    }
                    if (status == PlanStatus.DONE && check > 0f) {
                        // The check draws itself: short stroke, then the long one.
                        val a = Offset(size.width * 0.28f, size.height * 0.52f)
                        val b = Offset(size.width * 0.44f, size.height * 0.68f)
                        val e = Offset(size.width * 0.74f, size.height * 0.36f)
                        val t1 = (check / 0.4f).coerceAtMost(1f)
                        val t2 = ((check - 0.4f) / 0.6f).coerceIn(0f, 1f)
                        val cw = 1.6.dp.toPx()
                        drawLine(Color.White, a, a + (b - a) * t1, cw, StrokeCap.Round)
                        if (t2 > 0f) drawLine(Color.White, b, b + (e - b) * t2, cw, StrokeCap.Round)
                    }
                }
            }
        }
        Spacer(Modifier.width(IrisDimens.space6))
        Text(
            "$n. $text", style = IrisType.caption,
            color = when (status) { PlanStatus.DOING -> c.text; PlanStatus.TODO -> c.textSecondary; else -> c.textTertiary },
            textDecoration = if (status == PlanStatus.SKIPPED) TextDecoration.LineThrough else null,
            modifier = Modifier.weight(1f).padding(top = IrisDimens.space2, bottom = IrisDimens.space8),
        )
    }
}

/** Progress ring that fills as steps finish; turns into a filled success dot at the end. */
@Composable
fun ProgressRing(progress: Float, done: Boolean, modifier: Modifier = Modifier) {
    val c = Iris.colors
    val track = c.outline
    val fill = com.iris.localai.ui.motion.selectTint(if (done) c.success else c.accent, "ringFill")
    // Beta4 r2：进度环不再一格一格跳，跟进度条一样用 Smooth 弹簧追新值。
    val p by androidx.compose.animation.core.animateFloatAsState(progress.coerceIn(0f, 1f), com.iris.localai.ui.motion.motionSpec(com.iris.localai.ui.motion.IrisMotion.Smooth, 0.0005f), label = "ring")
    Canvas(modifier) {
        val w = IrisDimens.space2.toPx()
        drawCircle(track, size.minDimension / 2 - w / 2, style = Stroke(w))
        drawArc(fill, -90f, 360f * p, false, style = Stroke(w, cap = StrokeCap.Round),
            topLeft = Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w))
    }
}
