package com.iris.localai.ui.agent

import android.widget.Toast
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.I18n
import com.iris.localai.IrisApp
import com.iris.localai.R
import com.iris.localai.agent.plugins.DshLite
import com.iris.localai.agent.plugins.DshMarketItem
import com.iris.localai.agent.plugins.InstalledPlugin
import com.iris.localai.ui.components.ConfirmDialog
import com.iris.localai.ui.components.Divider
import com.iris.localai.ui.components.GroupFootnote
import com.iris.localai.ui.components.IrisButton
import com.iris.localai.ui.components.IrisButtonStyle
import com.iris.localai.ui.components.IrisProgressBar
import com.iris.localai.ui.components.ScrollBody
import com.iris.localai.ui.components.SectionTitle
import com.iris.localai.ui.components.SettingsGroup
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
            "compatible" -> I18n.s(R.string.v3755_dsh_migrated)
            "partial" -> I18n.s(R.string.v3755_dsh_partial_tag)
            "unsupported" -> I18n.s(R.string.v3755_dsh_unsupported_tag)
            else -> I18n.s(R.string.v3755_dsh_installed_tag)
        }
        return "${m.name} v${m.version} · $tag：${m.dshNote.ifBlank { I18n.s(R.string.v3755_dsh_installed_tag) }}"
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
                note = it.message ?: I18n.s(R.string.v3755_dsh_failed)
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
            busyText = I18n.s(R.string.v3755_dsh_read_pkg)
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
                                if (total > 40L * 1024 * 1024) error(I18n.s(R.string.v3755_dsh_pkg_too_big))
                                out.write(buf, 0, n)
                            }
                            out.toByteArray()
                        } ?: error(I18n.s(R.string.v3755_dsh_cannot_read))
                    }
                    withContext(Dispatchers.IO) {
                        manager.installDshTgz(bytes, I18n.s(R.string.v3755_dsh_import_source, uri.lastPathSegment.orEmpty())).getOrThrow()
                    }
                }
                busyKey = null
                r.onSuccess { p ->
                    val text = describe(p)
                    message = if (p.manifest.dshCompat == "unsupported") I18n.s(R.string.v3755_dsh_import_unsupported, text) else text
                    failed = p.manifest.dshCompat == "unsupported"
                    toast(text)
                }.onFailure { e ->
                    message = I18n.s(R.string.v3755_dsh_import_failed, e.message ?: e.javaClass.simpleName)
                    failed = true
                }
            }
        }
    }

    fun install(item: DshMarketItem) {
        if (busyKey != null) return
        busyKey = "install:${item.name}"
        busyText = I18n.s(R.string.v3755_dsh_installing_title, item.title)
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
                message = I18n.s(R.string.v3755_dsh_install_failed, e.message ?: e.javaClass.simpleName)
                failed = true
            }
        }
    }

    SubpageScaffold(I18n.s(R.string.v3755_dsh_title), onBack) {
        ScrollBody {
            Spacer(Modifier.height(IrisDimens.space8))
            GroupFootnote(I18n.s(R.string.v3755_dsh_intro))

            Row(
                Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4),
                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
            ) {
                IrisButton(I18n.s(R.string.v3755_dsh_import_local), { picker.launch(arrayOf("application/gzip", "application/x-gzip", "application/x-tar", "*/*")) }, modifier = Modifier.weight(1f), compact = true)
                IrisButton(if (loading) I18n.s(R.string.v3755_dsh_fetching) else I18n.s(R.string.v3755_dsh_refresh), { loadMarket(true) }, style = IrisButtonStyle.Tonal, modifier = Modifier.weight(1f), compact = true, enabled = !loading && busyKey == null)
            }

            if (busyKey != null) {
                Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space6)) {
                    SettingsGroup {
                        Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), verticalArrangement = Arrangement.spacedBy(IrisDimens.space6)) {
                            IrisProgressBar(null)
                            Text(busyText.ifBlank { I18n.s(R.string.v3755_dsh_processing) }, style = IrisType.caption, color = c.textSecondary)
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
                IrisButton(I18n.s(R.string.v3755_dsh_tab_market, items.size - items.count { it.name.lowercase() in builtInDsh }), { showInstalled = false }, modifier = Modifier.weight(1f), style = if (!showInstalled) IrisButtonStyle.Primary else IrisButtonStyle.Tonal, compact = true)
                IrisButton(I18n.s(R.string.v3755_dsh_tab_installed, installed.size), { showInstalled = true }, modifier = Modifier.weight(1f), style = if (showInstalled) IrisButtonStyle.Primary else IrisButtonStyle.Tonal, compact = true)
            }

            if (showInstalled) {
                SectionTitle(I18n.s(R.string.v3755_dsh_installed_title))
                if (installed.isEmpty()) {
                    Text(I18n.s(R.string.v3755_dsh_installed_empty), style = IrisType.secondary, color = c.textTertiary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space12))
                }
                installed.forEach { p ->
                    SettingsGroup {
                        Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("${p.manifest.name}  v${p.manifest.version}", style = IrisType.row, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val badge = when (p.manifest.dshCompat) {
                                    "partial" -> I18n.s(R.string.v3755_dsh_badge_partial)
                                    "unsupported" -> I18n.s(R.string.v3755_dsh_badge_unsupported)
                                    "compatible" -> I18n.s(R.string.v3755_dsh_badge_compatible)
                                    else -> I18n.s(R.string.v3755_dsh_badge_iridis)
                                }
                                Text(badge, style = IrisType.caption, color = if (p.manifest.dshCompat == "unsupported") c.danger else if (p.manifest.dshCompat == "partial") c.warning else c.accent)
                                if (p.manifest.dshNote.isNotBlank()) Text(p.manifest.dshNote, style = IrisType.caption, color = c.textSecondary)
                            }
                            IrisButton(if (p.state.enabled) I18n.s(R.string.v3755_dsh_disable) else I18n.s(R.string.v3755_dsh_enable), { manager.setEnabled(p.manifest.id, !p.state.enabled) }, style = IrisButtonStyle.Text, compact = true)
                            IrisButton(I18n.s(R.string.v3755_dsh_uninstall), { manager.uninstall(p.manifest.id); toast(I18n.s(R.string.v3755_dsh_uninstalled)) }, style = IrisButtonStyle.Text, compact = true)
                        }
                    }
                }
                GroupFootnote(I18n.s(R.string.v3755_dsh_installed_note))
            } else {
                OutlinedTextField(
                    query, { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4),
                    singleLine = true,
                    label = { Text(I18n.s(R.string.v3755_dsh_search_hint)) },
                    shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                )
                note?.let {
                    Text(it, style = IrisType.caption, color = c.textTertiary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = 2.dp))
                }
                when {
                    loading && items.isEmpty() -> Text(I18n.s(R.string.v3755_dsh_loading_index), style = IrisType.secondary, color = c.textSecondary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space16))
                    loaded && filtered.isEmpty() -> Text(I18n.s(R.string.v3755_dsh_no_match), style = IrisType.secondary, color = c.textSecondary, modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space16))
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
                                I18n.s(R.string.v3755_dsh_load_more, filtered.size - visibleCount),
                                { visibleCount += 60 },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space8),
                                style = IrisButtonStyle.Tonal,
                                compact = true,
                            )
                        }
                    }
                }
                GroupFootnote(I18n.s(R.string.v3755_dsh_market_note))
            }
            Spacer(Modifier.height(IrisDimens.space16))
        }
    }

    confirmInstall?.let { item ->
        ConfirmDialog(
            I18n.s(R.string.v3755_dsh_confirm_title, item.title),
            I18n.s(R.string.v3755_dsh_confirm_msg, item.name, item.version, item.sourceType),
            I18n.s(R.string.v3755_dsh_confirm_ok),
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
    SettingsGroup {
        Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), verticalArrangement = Arrangement.spacedBy(IrisDimens.space4)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                Text(item.title, style = IrisType.row, color = c.text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (installed) Text(I18n.s(R.string.v3755_dsh_installed_badge), style = IrisType.caption, color = c.accent)
                IrisButton(
                    if (installing) I18n.s(R.string.v3755_dsh_migrating) else if (installed) I18n.s(R.string.v3755_dsh_reinstall) else I18n.s(R.string.v3755_dsh_install),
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
                if (item.sourceType == "npm") I18n.s(R.string.v3755_dsh_npm) else I18n.s(R.string.v3755_dsh_not_downloadable, item.sourceType),
            ).joinToString(" · ")
            Text(meta, style = IrisType.caption, color = c.textTertiary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    Spacer(Modifier.height(IrisDimens.space8))
}
