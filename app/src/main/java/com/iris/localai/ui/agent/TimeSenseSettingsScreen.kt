package com.iris.localai.ui.agent

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.I18n
import com.iris.localai.IrisApp
import com.iris.localai.R
import com.iris.localai.agent.core.TimeSenseMode
import com.iris.localai.ui.components.CheckRow
import com.iris.localai.ui.components.Divider
import com.iris.localai.ui.components.GroupFootnote
import com.iris.localai.ui.components.ScrollBody
import com.iris.localai.ui.components.SectionTitle
import com.iris.localai.ui.components.SettingsGroup
import com.iris.localai.ui.components.SettingsRow
import com.iris.localai.ui.components.SubpageScaffold
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisType

/**
 * 3.7.46：时间感（内置 time-sense）独立设置页。插件页的「时间感（time-sense）」条目点击进入，
 * 和「图片理解」一样是能点的入口，不用再去 设置 › 智能体 里翻。
 */
@Composable
fun TimeSenseSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val agent = remember { (context.applicationContext as IrisApp).container.agent }
    val s by agent.settings.settings.collectAsStateWithLifecycle()
    val c = Iris.colors
    val mode = TimeSenseMode.parse(s.timeSense)

    SubpageScaffold(I18n.s(R.string.v3744_ts_title), onBack) {
        ScrollBody {
            Spacer(Modifier.height(IrisDimens.space8))
            Text(
                I18n.s(R.string.v3744_ts_note),
                style = IrisType.secondary, color = c.textSecondary,
                modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space8),
            )
            SectionTitle("开启范围")
            SettingsGroup {
                val opts = listOf(
                    TimeSenseMode.GLOBAL to R.string.v3744_ts_global,
                    TimeSenseMode.CHARACTER_ONLY to R.string.v3744_ts_char,
                    TimeSenseMode.OFF to R.string.v3744_ts_off,
                )
                opts.forEachIndexed { i, (m, res) ->
                    if (i > 0) Divider()
                    CheckRow(I18n.s(res), selected = mode == m) {
                        agent.settings.update { it.copy(timeSense = m.key) }
                    }
                }
            }
            GroupFootnote("当前生效：" + when (mode) {
                TimeSenseMode.GLOBAL -> "所有对话都会注入精确到秒的当前时间。"
                TimeSenseMode.CHARACTER_ONLY -> "只在角色卡对话里注入当前时间，普通对话不注入。"
                TimeSenseMode.OFF -> "已关闭，不注入时间。"
            })
            SectionTitle("当前状态")
            SettingsGroup {
                SettingsRow("时间感", subtitle = when (mode) {
                    TimeSenseMode.GLOBAL -> "全局开启（所有对话）"
                    TimeSenseMode.CHARACTER_ONLY -> "只对角色卡开启"
                    TimeSenseMode.OFF -> "已关闭"
                })
                Divider()
                SettingsRow("注入内容", subtitle = "精确到秒的当前时间（含星期、时区）+「时长实算、判断完成看真实状态、不许猜时间」的规则")
            }
        }
    }
}