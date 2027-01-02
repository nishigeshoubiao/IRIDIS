package com.iris.localai.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.data.ChatExport
import com.iris.localai.data.ChatMessage
import com.iris.localai.data.Conversation
import com.iris.localai.data.Role
import com.iris.localai.ui.components.IrisButton
import com.iris.localai.ui.components.IrisSheet
import com.iris.localai.ui.components.SheetHeader
import com.iris.localai.ui.icons.IrisIcons
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisType

/**
 * 3.7.238：生成对话长图前的勾选面板。
 * 默认勾选整段对话（等同滚动截图），也可以取消/只留几条好玩的消息再生成图片分享。
 */
@Composable
internal fun ChatImageSheet(
    conv: Conversation,
    onDismiss: () -> Unit,
    onGenerate: (List<ChatMessage>) -> Unit,
) {
    val c = Iris.colors
    val messages = remember(conv.id, conv.messages) {
        conv.messages.filter { m ->
            val body = if (m.role == Role.USER) m.content else ChatExport.text(m)
            body.isNotBlank() || (m.role == Role.USER && m.attachments.isNotEmpty())
        }
    }
    val allIds = remember(messages) { messages.map { it.id }.toSet() }
    var selected by remember(messages) { mutableStateOf(allIds) }
    val allSelected = selected.size == allIds.size && allIds.isNotEmpty()

    IrisSheet(onDismiss) {
        SheetHeader(
            I18n.s(R.string.v3790_chat_image_title),
            trailing = {
                if (messages.isNotEmpty()) {
                    Text(
                        I18n.s(if (allSelected) R.string.v3790_chat_image_none else R.string.v3790_chat_image_all),
                        style = IrisType.label,
                        color = c.accent,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { selected = if (allSelected) emptySet() else allIds }
                            .padding(horizontal = IrisDimens.space12, vertical = IrisDimens.space8),
                    )
                }
            },
        )
        Text(
            I18n.s(R.string.v3790_chat_image_hint) + " · " + I18n.s(R.string.v3790_chat_image_count, selected.size),
            style = IrisType.caption,
            color = c.textTertiary,
            modifier = Modifier.padding(horizontal = IrisDimens.space16, vertical = IrisDimens.space4),
        )
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
            items(messages, key = { it.id }) { m ->
                val on = m.id in selected
                val preview = remember(m.id, m.content, m.attachments) {
                    val body = if (m.role == Role.USER) m.content else ChatExport.text(m)
                    body.trim().ifBlank {
                        if (m.role == Role.USER && m.attachments.isNotEmpty()) "［附件］" + m.attachments.joinToString("、") { it.name } else ""
                    }.replace('\n', ' ').replace(Regex("\\s+"), " ").take(140)
                }
                val who = if (m.role == Role.USER) I18n.s(R.string.v3790_chat_image_you)
                else m.modelName?.trim()?.takeIf { it.isNotEmpty() } ?: I18n.s(R.string.v3790_chat_image_ai)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { selected = if (on) selected - m.id else selected + m.id }
                        .padding(horizontal = IrisDimens.space16, vertical = IrisDimens.space8),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(if (on) c.accent else Color.Transparent)
                            .border(1.5.dp, if (on) c.accent else c.textTertiary, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (on) Icon(Icons.Outlined.Check, null, tint = c.onAccent, modifier = Modifier.size(14.dp))
                    }
                    Spacer(Modifier.width(IrisDimens.space12))
                    Column(Modifier.weight(1f)) {
                        Text(who, style = IrisType.label, color = if (m.role == Role.USER) c.accent else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(preview, style = IrisType.secondary, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        IrisButton(
            text = I18n.s(R.string.v3790_chat_image_generate),
            onClick = {
                val chosen = messages.filter { it.id in selected }
                if (chosen.isNotEmpty()) onGenerate(chosen)
                onDismiss()
            },
            enabled = selected.isNotEmpty(),
            icon = IrisIcons.Image,
            modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.space16, vertical = IrisDimens.space12),
        )
    }
}
