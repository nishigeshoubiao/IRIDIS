package com.iris.localai.ui.agent

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.IrisApp
import com.iris.localai.agent.plugins.DshLite
import com.iris.localai.agent.plugins.DshMarketItem
import com.iris.localai.agent.plugins.InstalledPlugin
import com.iris.localai.ui.components.ConfirmDialog
import com.iris.localai.ui.components.GroupFootnote
import com.iris.localai.ui.components.IrisButton
import com.iris.localai.ui.components.IrisButtonStyle
import com.iris.localai.ui.components.IrisProgressBar
import com.iris.localai.ui.components.ScrollBody
import com.iris.localai.ui.components.SectionTitle
import com.iris.localai.ui.components.SettingsGroup
import com.iris.localai.ui.components.SettingsRow
import com.iris.localai.ui.components.Divider
import com.iris.localai.ui.components.SubpageScaffold
import com.iris.localai.ui.components.irisTextFieldColors
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 3.7.35：DSH 插件市场 · 轻量兼容。
 * 3.7.36：内置 DSH 引擎已移除；联网搜索与 DSH-Genui 已原生内置，不再依赖本市场安装。
 * 不启动 DSH 引擎、不执行插件 JS：只把包内 SKILL.md 技能/提示词包和远程 MCP 配置迁移到 IRIDIS；
 * 带 JS 逻辑的插件明确标记为「部分兼容 / 不支持」。支持市场安装和本地 .tgz 导入。
 */
@Composable
fun DshLiteMarketScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as IrisApp
    val manager = remember { app.container.agent.plugins }
    val installed by manager.plugins.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val c = Iris.colors

    var items by remember { mutableStateOf<List<DshMarketItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var busyKey by remember { mutableStateOf<String?>(null) }
    var busyText by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var confirmInstall by remember { mutableStateOf<DshMarketItem?>(null) }
    var showInstalled by rememberSaveable { mutableStateOf(false) }
    // 3.7.43：市场有 1.6 万条，先渲染 60 条，滚到底再「加载更多」，避免一次 Compose 上万张卡片。
    var visibleCount by rememberSaveable { mutableStateOf(60) }
    LaunchedEffect(query) { visibleCount = 60 }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()

    fun describe(p: InstalledPlugin): String {
        val m = p.manifest
        val tag = when (m.dshCompat) {
            "compatible" -> "已迁移"
            "partial" -> "部分兼容"
            "unsupported" -> "不支持"
            else -> "已安装"
        }
        return "${m.name} v${m.version} · $tag：${m.dshNote.ifBlank { "已安装" }}"
    }

    fun loadMarket(force: Boolean) {
        if (loading) return
        loading = true
        note = null
        scope.launch {
            val r = runCatching { DshLite.loadMarket(context, force) }
            loading = false
            r.onSuccess { res ->
                items = res.items
                loaded = true
                note = res.note
            }.onFailure {
                note = it.message ?: "DSH 插件市场获取失败"
                if (items.isNotEmpty()) loaded = true
            }
        }
    }

    LaunchedEffect(Unit) { loadMarket(false) }

    val installedNames = remember(installed) {
        installed.mapNotNull { it.manifest.dshPackage.takeIf { n -> n.isNotBlank() } }.toSet()
    }
    // 3.7.36/3.7.44：联网搜索、DSH-Genui、time-sense 已原生内置，不再走轻量市场安装。
    val builtInDsh = setOf("dsh-genui", "@liustack/modsearch", "time-sense")
    val filtered = remember(items, query) {
        val q = query.trim()
        val list = items.filter { it.name.lowercase() !in builtInDsh }
        if (q.isEmpty()) list else list.filter { it.matches(q) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && busyKey == null) {
            busyKey = "local"
            busyText = "正在读取并解析 .tgz 插件包…"
            message = null
            failed = false
            scope.launch {
                val r = runCatching {
                    val bytes = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { ins ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > 40L * 1024 * 1024) error("插件包超过 40MB 上限")
                                out.write(buf, 0, n)
                            }
                            out.toByteArray()
                        } ?: error("读不到文件")
                    }
                    withContext(Dispatchers.IO) {
                        manager.installDshTgz(bytes, "DSH 本地导入：${uri.lastPathSegment.orEmpty()}").getOrThrow()
                    }
                }
                busyKey = null
                r.onSuccess { p ->
                    val text = describe(p)
                    message = if (p.manifest.dshCompat == "unsupported") "导入完成但标记为不支持：$text" else text
                    failed = p.manifest.dshCompat == "unsupported"
                    toast(text)
                }.onFailure { e ->
                    message = "导入失败：${e.message ?: e.javaClass.simpleName}"
                    failed = true
                }
            }
        }
    }

    fun install(item: DshMarketItem) {
        if (busyKey != null) return
        busyKey = "install:${item.name}"
        busyText = "正在下载并迁移「${item.title}」…"
        message = null
        failed = false
        scope.launch {
            val r = runCatching {
                withContext(Dispatchers.IO) { manager.installDshMarketItem(item).getOrThrow() }
            }
            busyKey = null
            r.onSuccess { p ->
                val text = describe(p)
                message = text
                failed = p.manifest.dshCompat == "unsupported"
                toast(text)
            }.onFailure { e ->
                message = "安装失败：${e.message ?: e.javaClass.simpleName}"
                failed = true
            }
        }
    }

    SubpageScaffold("DSH 插件市场 · 轻量兼容", onBack) {
        ScrollBody {
            Spacer(Modifier.height(IrisDimens.space8))
            Text(
                "DSH 引擎已彻底移除：联网搜索和 DSH-Genui 已直接内置在 IRIDIS 原生对话中，无需安装。这里只做轻量兼容：从 DSH 官方市场安装或导入本地 .tgz，自动把包里的 SKILL.md 技能/提示词包和远程 MCP 配置迁移到 IRIDIS；DSH 插件的 JS 逻辑不会执行，带 JS 的插件会明确标记「部分兼容」或「不支持」。",
                style = IrisType.secondary, color = c.textSecondary,
                modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space8),
            )

            SectionTitle("已内置能力（无需安装）")
            SettingsGroup {
                SettingsRow(
                    "联网搜索",
                    subtitle = "原生 web_search / web_fetch，默认开启 · 普通对话直接可用",
                    icon = com.iris.localai.ui.icons.IrisIcons.Globe,
                )
                Divider()
                SettingsRow(
                    "DSH-Genui",
                    subtitle = "原生 GenUI 交互卡片：表单、图表、计算器、看板等直接用 schemaJson 渲染并可回传对话",
                    subtitleMaxLines = 2,
                    icon = com.iris.localai.ui.icons.IrisIcons.Plug,
                )
                Divider()
                SettingsRow(
                    "图片理解（原 modlens）",
                    subtitle = "纯文本模型识图：自动转写图片文字/画面/图表；可选 Gemini 免费 Key 或 OpenAI 兼容视觉接口，离线 OCR 兜底",
                    subtitleMaxLines = 2,
                    icon = com.iris.localai.ui.icons.IrisIcons.Plug,
                )
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter),
                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
            ) {
                IrisButton("导入本地 .tgz", { picker.launch(arrayOf("application/gzip", "application/x-gzip", "application/x-tar", "*/*")) }, modifier = Modifier.weight(1f), compact = true)
                IrisButton(if (loading) "获取中…" else "刷新市场", { loadMarket(true) }, style = IrisButtonStyle.Tonal, modifier = Modifier.weight(1f), compact = true, enabled = !loading && busyKey == null)
            }

            if (busyKey != null) {
                Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space6)) {
                    SettingsGroup {
                        Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), verticalArrangement = Arrangement.spacedBy(IrisDimens.space6)) {
                            IrisProgressBar(null)
                            Text(busyText.ifBlank { "正在处理…" }, style = IrisType.caption, color = c.textSecondary)
                        }
                    }
                }
            }
            message?.let { msg ->
                Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4)) {
                    SettingsGroup {
                        Text(msg, style = IrisType.secondary, color = if (failed) c.danger else c.text, modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8))
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4),
                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
            ) {
                IrisButton("市场（${items.size - items.count { it.name.lowercase() in builtInDsh }}）", { showInstalled = false }, modifier = Modifier.weight(1f), style = if (!showInstalled) IrisButtonStyle.Primary else IrisButtonStyle.Tonal, compact = true)
                IrisButton("已安装（${installed.size}）", { showInstalled = true }, modifier = Modifier.weight(1f), style = if (showInstalled) IrisButtonStyle.Primary else IrisButtonStyle.Tonal, compact = true)
            }

            if (showInstalled) {
                SectionTitle("已安装插件")
                if (installed.isEmpty()) {
                    Text("还没有安装插件。", style = IrisType.secondary, color = c.textTertiary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space12))
                }
                installed.forEach { p ->
                    SettingsGroup {
                        Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("${p.manifest.name}  v${p.manifest.version}", style = IrisType.row, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val badge = when (p.manifest.dshCompat) {
                                    "partial" -> "DSH 部分兼容（JS 不支持）"
                                    "unsupported" -> "不支持（DSH JS 插件）"
                                    "compatible" -> "DSH 轻量兼容（技能 / MCP）"
                                    else -> "IRIDIS 插件"
                                }
                                Text(badge, style = IrisType.caption, color = if (p.manifest.dshCompat == "unsupported") c.danger else if (p.manifest.dshCompat == "partial") c.warning else c.accent)
                                if (p.manifest.dshNote.isNotBlank()) Text(p.manifest.dshNote, style = IrisType.caption, color = c.textSecondary)
                            }
                            IrisButton(if (p.state.enabled) "停用" else "启用", { manager.setEnabled(p.manifest.id, !p.state.enabled) }, style = IrisButtonStyle.Text, compact = true)
                            IrisButton("卸载", { manager.uninstall(p.manifest.id); toast("已卸载") }, style = IrisButtonStyle.Text, compact = true)
                        }
                    }
                }
                GroupFootnote("轻量兼容插件和普通 IRIDIS 插件一样管理；卸载会连同迁移过来的技能与 MCP 服务器一起移除。")
            } else {
                OutlinedTextField(
                    query, { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4),
                    singleLine = true,
                    label = { Text("搜索 DSH 插件：名称 / 功能 / 关键词") },
                    shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                )
                note?.let {
                    Text(it, style = IrisType.caption, color = c.textTertiary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = 2.dp))
                }
                when {
                    loading && items.isEmpty() -> Text("正在获取 DSH 插件市场索引…", style = IrisType.secondary, color = c.textSecondary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space16))
                    loaded && filtered.isEmpty() -> Text("没有找到匹配的插件，换个关键词试试。", style = IrisType.secondary, color = c.textSecondary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space16))
                    else -> {
                        filtered.take(visibleCount).forEach { item ->
                            DshLiteCard(
                                item = item,
                                installed = item.name in installedNames,
                                busy = busyKey != null,
                                installing = busyKey == "install:${item.name}",
                                onInstall = { confirmInstall = item },
                            )
                        }
                        if (filtered.size > visibleCount) {
                            IrisButton(
                                "加载更多（还有 ${filtered.size - visibleCount} 个）",
                                { visibleCount += 60 },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space8),
                                style = IrisButtonStyle.Tonal,
                                compact = true,
                            )
                        }
                    }
                }
                GroupFootnote("目录来自 DSH Go 同款插件商店源 dsh.so（cdn.dsh.so，精选榜 1200+ 条，完整索引与旧 chimneys 市场作兜底，6 小时缓存）；time-sense 等点名插件直接内置在列表顶部。点击安装会从 npmmirror / npmjs 下载 .tgz 并自动迁移：能迁移的只有技能/提示词包和远程 MCP，DSH 插件 JS 代码不会运行。DSH 引擎已移除；联网搜索和 DSH-Genui 已直接内置在 IRIDIS 原生对话中，无需在这里安装。")
            }
            Spacer(Modifier.height(IrisDimens.space16))
        }
    }

    confirmInstall?.let { item ->
        ConfirmDialog(
            "安装 DSH 插件「${item.title}」？",
            "将从国内镜像下载 ${item.name}@${item.version}（${item.sourceType}）。\n\n轻量兼容只迁移 SKILL.md 技能/提示词包和远程 MCP 配置；插件 JS 逻辑不会执行，含 JS 的插件会标记为部分兼容或不支持。",
            "下载并迁移",
            onConfirm = {
                confirmInstall = null
                install(item)
            },
            onDismiss = { confirmInstall = null },
        )
    }
}

@Composable
private fun DshLiteCard(
    item: DshMarketItem,
    installed: Boolean,
    busy: Boolean,
    installing: Boolean,
    onInstall: () -> Unit,
) {
    val c = Iris.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space6)) {
        SettingsGroup {
            Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), verticalArrangement = Arrangement.spacedBy(IrisDimens.space4)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                    Text(item.title, style = IrisType.row, color = c.text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (installed) Text("已安装", style = IrisType.caption, color = c.accent)
                    IrisButton(
                        if (installing) "迁移中…" else if (installed) "重新迁移" else "安装",
                        onInstall, compact = true, enabled = !busy,
                    )
                }
                if (item.description.isNotBlank()) {
                    Text(item.description, style = IrisType.secondary, color = c.textSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                val meta = listOfNotNull(
                    item.name,
                    "v${item.version}",
                    item.author.takeIf { it.isNotBlank() },
                    item.category.takeIf { it.isNotBlank() },
                    if (item.sourceType == "npm") "npm" else "${item.sourceType}（暂不下载）",
                ).joinToString(" · ")
                Text(meta, style = IrisType.caption, color = c.textTertiary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
