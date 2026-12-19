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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.I18n
import com.iris.localai.IrisApp
import com.iris.localai.R
import com.iris.localai.agent.plugins.InstalledPlugin
import com.iris.localai.agent.plugins.PluginCatalogItem
import com.iris.localai.agent.plugins.PluginManager
import com.iris.localai.agent.plugins.PluginSourceState
import com.iris.localai.agent.tools.SkillInfo
import com.iris.localai.ui.components.Chevron
import com.iris.localai.ui.components.ConfirmDialog
import com.iris.localai.ui.components.Divider
import com.iris.localai.ui.components.GroupFootnote
import com.iris.localai.ui.components.IrisButton
import com.iris.localai.ui.components.IrisButtonStyle
import com.iris.localai.ui.components.ScrollBody
import com.iris.localai.ui.components.SectionTitle
import com.iris.localai.ui.components.SettingsGroup
import com.iris.localai.ui.components.SettingsRow
import com.iris.localai.ui.components.SubpageScaffold
import com.iris.localai.ui.components.SwitchRow
import com.iris.localai.ui.components.irisTextFieldColors
import com.iris.localai.ui.icons.IrisIcons
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置 › 智能体 › 插件：
 *  - 内置能力（联网搜索 / 时间感 / DSH-Genui / 图片理解 / MCP / 技能）与 DSH 轻量市场入口；
 *  - 插件源：内置精选 + 可添加/删除的在线插件源（catalog.json 直链），进入页面自动在线拉取目录；
 *  - 插件市场：聚合所有源的插件，一键在线下载安装；
 *  - 已安装：启用/禁用、卸载；手动从 URL / 本地 zip/json/tgz 安装。
 */
@Composable
fun PluginPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val agent = remember { (context.applicationContext as IrisApp).container.agent }
    val manager = agent.plugins
    val installed by manager.plugins.collectAsStateWithLifecycle()
    val sourceStates by manager.sourceStates.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val c = Iris.colors
    var installingKey by remember { mutableStateOf<String?>(null) }
    var url by remember { mutableStateOf("") }
    var sourceUrl by remember { mutableStateOf("") }
    var sourceName by remember { mutableStateOf("") }
    var addingSource by remember { mutableStateOf(false) }
    var refreshingAll by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<InstalledPlugin?>(null) }
    var showDshLite by rememberSaveable { mutableStateOf(false) }
    var showVision by rememberSaveable { mutableStateOf(false) }
    var showTimeSense by rememberSaveable { mutableStateOf(false) }
    val mcpServers by agent.mcp.servers.collectAsStateWithLifecycle()
    val agentSettings by agent.settings.settings.collectAsStateWithLifecycle()
    val skills by produceState(emptyList<SkillInfo>(), installed) {
        value = withContext(Dispatchers.IO) { agent.skills.invalidate(); runCatching { agent.skills.all() }.getOrDefault(emptyList()) }
    }
    var showMcp by rememberSaveable { mutableStateOf(false) }
    var showSkillsList by rememberSaveable { mutableStateOf(false) }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()

    fun runInstall(label: String, key: String, block: () -> Result<*>) {
        if (installingKey != null) return
        installingKey = key
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { block().getOrThrow() } }
            installingKey = null
            toast(r.fold({ I18n.s(R.string.v3755_pg_toast_done, label) }, { I18n.s(R.string.v3755_pg_toast_fail, label, it.message ?: it.javaClass.simpleName) }))
        }
    }

    // 进入插件页时自动拉取在线插件源（5 分钟内已成功拉过的不重复请求）
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { manager.refreshAll(force = false) } }
    }

    fun addSource() {
        val u = sourceUrl.trim()
        if (u.isBlank()) { toast(I18n.s(R.string.v3755_pg_toast_need_url)); return }
        if (addingSource) return
        addingSource = true
        scope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                val r = manager.addSource(u, sourceName)
                val src = r.getOrNull() ?: return@withContext false to (r.exceptionOrNull()?.message ?: I18n.s(R.string.v3755_pg_toast_fail, I18n.s(R.string.v3755_pg_add_source), r.exceptionOrNull()?.message ?: "?"))
                manager.refreshSource(src.id)
                val st = manager.sourceStates.value.firstOrNull { it.source.id == src.id }
                val err = st?.error
                if (err == null) true to I18n.s(R.string.v3755_pg_source_added, src.name, st?.items?.size ?: 0)
                else false to I18n.s(R.string.v3755_pg_source_saved_fail, err)
            }
            addingSource = false
            if (ok) { sourceUrl = ""; sourceName = "" }
            toast(msg)
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runInstall(I18n.s(R.string.v3755_pg_install_local), "local") {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("cannot read file")
            // 3.7.35：gzip 魔数的 .tgz 按 DSH 插件做轻量迁移（技能/提示词包 + MCP，JS 标记不支持）
            if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                manager.installDshTgz(bytes, "DSH local: ${uri.lastPathSegment.orEmpty()}").onSuccess { p ->
                    toast("DSH: ${p.manifest.dshCompat.ifBlank { "done" }} · ${p.manifest.dshNote}")
                }
            } else {
                manager.installZip(bytes, "file:${uri.lastPathSegment.orEmpty()}")
            }
        }
    }

    val market: List<PluginCatalogItem> = sourceStates.flatMap { it.items }.distinctBy { it.manifest.id }
    val hasDefaultSource = PluginManager.DEFAULT_SOURCE_URLS.all { url -> sourceStates.any { it.source.url == url } }

    if (showMcp) {
        BackHandler { showMcp = false }
        McpPage(onBack = { showMcp = false })
        return
    }
    if (showVision) {
        VisionSettingsScreen(onBack = { showVision = false })
        return
    }
    if (showTimeSense) {
        TimeSenseSettingsScreen(onBack = { showTimeSense = false })
        return
    }
    if (showDshLite) {
        DshLiteMarketScreen(onBack = { showDshLite = false })
        return
    }

    SubpageScaffold(I18n.s(R.string.v3755_pg_title), onBack) {
        ScrollBody {
            Spacer(Modifier.height(IrisDimens.space8))
            GroupFootnote(I18n.s(R.string.v3755_pg_intro))

            // ---- 内置能力 ----
            SectionTitle(I18n.s(R.string.v3755_pg_cap_title))
            val enabledMcp = mcpServers.count { it.enabled }
            val enabledMcpTools = mcpServers.filter { it.enabled }.sumOf { s -> s.tools.count { it.name !in s.disabledTools } }
            val tsMode = com.iris.localai.agent.core.TimeSenseMode.parse(agentSettings.timeSense)
            val tsLabel = I18n.s(when (tsMode) {
                com.iris.localai.agent.core.TimeSenseMode.GLOBAL -> R.string.v3744_ts_global
                com.iris.localai.agent.core.TimeSenseMode.CHARACTER_ONLY -> R.string.v3744_ts_char
                com.iris.localai.agent.core.TimeSenseMode.OFF -> R.string.v3744_ts_off
            })
            SettingsGroup {
                SettingsRow(
                    I18n.s(R.string.v3755_pg_cap_web),
                    subtitle = I18n.s(R.string.v3755_pg_cap_web_sub),
                    subtitleMaxLines = 2,
                    icon = IrisIcons.Globe,
                )
                Divider()
                SettingsRow(
                    I18n.s(R.string.v3755_pg_cap_time),
                    subtitle = I18n.s(R.string.v3755_pg_cap_time_sub, tsLabel),
                    subtitleMaxLines = 2,
                    onClick = { showTimeSense = true },
                    trailing = { Chevron() },
                    icon = IrisIcons.Globe,
                )
                Divider()
                SettingsRow(
                    I18n.s(R.string.v3755_pg_cap_genui),
                    subtitle = I18n.s(R.string.v3755_pg_cap_genui_sub),
                    subtitleMaxLines = 2,
                    icon = IrisIcons.Plug,
                )
                Divider()
                SettingsRow(
                    I18n.s(R.string.v3755_pg_cap_vision),
                    subtitle = I18n.s(R.string.v3755_pg_cap_vision_sub, com.iris.localai.agent.vision.VisionConfig.status(context)),
                    subtitleMaxLines = 2,
                    onClick = { showVision = true },
                    trailing = { Chevron() },
                    icon = IrisIcons.Plug,
                )
                Divider()
                SettingsRow(
                    I18n.s(R.string.v3755_pg_cap_mcp),
                    subtitle = if (mcpServers.isEmpty()) I18n.s(R.string.v3755_pg_cap_mcp_empty)
                    else I18n.s(R.string.v3755_pg_cap_mcp_count, enabledMcp, mcpServers.size, enabledMcpTools),
                    onClick = { showMcp = true },
                    trailing = { Chevron() },
                )
                Divider()
                SettingsRow(
                    I18n.s(R.string.v3755_pg_cap_skills),
                    subtitle = I18n.s(R.string.v3755_pg_cap_skills_count, skills.size) + if (showSkillsList) "" else " · " + I18n.s(R.string.v3755_pg_tap_expand),
                    subtitleMaxLines = 2,
                    onClick = { showSkillsList = !showSkillsList },
                    trailing = { Chevron() },
                )
                if (showSkillsList) {
                    Divider()
                    if (skills.isEmpty()) {
                        SettingsRow(I18n.s(R.string.v3755_pg_skills_empty), subtitle = I18n.s(R.string.v3755_pg_skills_empty_sub), subtitleMaxLines = 2)
                    } else {
                        skills.forEachIndexed { i, sk ->
                            if (i > 0) Divider()
                            SettingsRow(sk.name, subtitle = sk.description.ifBlank { "—" }, subtitleMaxLines = 2)
                        }
                    }
                }
                Divider()
                SettingsRow(
                    I18n.s(R.string.v3755_pg_dsh_market),
                    subtitle = I18n.s(R.string.v3755_pg_dsh_market_sub),
                    subtitleMaxLines = 2,
                    onClick = { showDshLite = true },
                    trailing = { Chevron() },
                    icon = IrisIcons.Plug,
                )
            }
            GroupFootnote(I18n.s(R.string.v3755_pg_cap_note))

            // ---- 插件源 ----
            SectionTitle(I18n.s(R.string.v3755_pg_sources, sourceStates.size))
            Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                IrisButton(if (refreshingAll) I18n.s(R.string.v3755_pg_refreshing) else I18n.s(R.string.v3755_pg_refresh_all), {
                    if (refreshingAll) return@IrisButton
                    refreshingAll = true
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { manager.refreshAll(force = true) } }
                        refreshingAll = false
                        val failed = manager.sourceStates.value.count { it.error != null && !it.source.builtin }
                        toast(if (failed == 0) I18n.s(R.string.v3755_pg_refresh_done) else I18n.s(R.string.v3755_pg_refresh_partial, failed))
                    }
                }, style = IrisButtonStyle.Tonal, compact = true, enabled = !refreshingAll)
                if (!hasDefaultSource) {
                    IrisButton(I18n.s(R.string.v3755_pg_restore_builtin), {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                manager.restoreDefaultSource()
                                manager.refreshAll(force = true)
                            }
                        }
                    }, style = IrisButtonStyle.Tonal, compact = true)
                }
            }
            sourceStates.forEach { st ->
                SourceCard(st, onRefresh = { scope.launch { withContext(Dispatchers.IO) { runCatching { manager.refreshSource(st.source.id) } } } }) {
                    val src = st.source
                    manager.removeSource(src.id)
                    toast(I18n.s(R.string.v3755_pg_source_deleted, src.name))
                }
            }
            SettingsGroup {
                Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8)) {
                    OutlinedTextField(
                        sourceName, { sourceName = it },
                        modifier = Modifier.weight(1f), singleLine = true,
                        label = { Text(I18n.s(R.string.v3755_pg_source_name)) }, shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                }
                Divider()
                OutlinedTextField(
                    sourceUrl, { sourceUrl = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space4),
                    singleLine = true,
                    label = { Text(I18n.s(R.string.v3755_pg_source_url)) },
                    shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8)) {
                    IrisButton(if (addingSource) I18n.s(R.string.v3755_pg_fetching) else I18n.s(R.string.v3755_pg_add_source), { addSource() }, enabled = !addingSource, modifier = Modifier.fillMaxWidth())
                }
            }
            GroupFootnote(I18n.s(R.string.v3755_pg_source_note))

            // ---- 插件市场 ----
            Spacer(Modifier.height(IrisDimens.space16))
            SectionTitle(I18n.s(R.string.v3755_pg_market, market.size))
            if (market.isEmpty()) {
                Text(
                    if (sourceStates.any { it.source.builtin.not() && it.loading }) I18n.s(R.string.v3755_pg_market_loading) else I18n.s(R.string.v3755_pg_market_empty),
                    style = IrisType.secondary, color = c.textTertiary,
                    modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space12),
                )
            }
            market.forEach { item ->
                val key = "market:${item.manifest.id}"
                val inst = installed.firstOrNull { it.manifest.id == item.manifest.id }
                CatalogCard(
                    item, installedId = inst,
                    busy = installingKey != null,
                    installingLabel = if (installingKey == key) I18n.s(R.string.v3755_pg_install_downloading) else null,
                    onInstall = {
                        runInstall(I18n.s(R.string.v3755_pg_install_label, item.manifest.name), key) { manager.installFromSource(item) }
                    },
                )
            }
            GroupFootnote(I18n.s(R.string.v3755_pg_market_note))

            // ---- 已安装 ----
            Spacer(Modifier.height(IrisDimens.space16))
            SectionTitle(I18n.s(R.string.v3755_pg_installed, installed.size))
            if (installed.isEmpty()) {
                Text(I18n.s(R.string.v3755_pg_installed_empty), style = IrisType.secondary, color = c.textTertiary,
                    modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space16))
            }
            installed.forEach { p ->
                SettingsGroup {
                    SwitchRow(
                        "${p.manifest.name}  v${p.manifest.version}", p.state.enabled,
                        subtitle = listOfNotNull(
                            p.manifest.description.takeIf { it.isNotBlank() },
                            I18n.s(R.string.v3755_pg_source_label, p.state.source),
                            when (p.manifest.dshCompat) {
                                "partial" -> I18n.s(R.string.v3755_pg_dsh_partial)
                                "unsupported" -> I18n.s(R.string.v3755_pg_dsh_unsupported)
                                "compatible" -> I18n.s(R.string.v3755_pg_dsh_compatible)
                                else -> null
                            },
                            p.manifest.dshNote.takeIf { it.isNotBlank() && p.manifest.dshCompat.isNotBlank() },
                        ).joinToString("\n"),
                    ) { on -> manager.setEnabled(p.manifest.id, on) }
                    Divider()
                    SettingsRow(
                        I18n.s(R.string.v3755_pg_contains),
                        subtitle = I18n.s(R.string.v3755_pg_contains_skills, p.skills.size) +
                            (if (p.manifest.mcp.isNotEmpty()) " " + I18n.s(R.string.v3755_pg_contains_mcp, p.manifest.mcp.size, p.manifest.mcp.joinToString(" / ") { it.name }) else ""),
                    )
                    Divider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                        if (p.manifest.mcp.isNotEmpty()) {
                            IrisButton(I18n.s(R.string.v3755_pg_mcp_token), {
                                agent.plugins.setEnabled(p.manifest.id, true)
                                onBack()
                            }, style = IrisButtonStyle.Tonal, compact = true, modifier = Modifier.weight(1.4f))
                        }
                        IrisButton(I18n.s(R.string.v3755_pg_uninstall), { deleting = p }, style = IrisButtonStyle.Tonal, compact = true, destructive = true, modifier = Modifier.weight(1f))
                    }
                }
            }
            GroupFootnote(I18n.s(R.string.v3755_pg_installed_note))

            // ---- 手动安装 ----
            Spacer(Modifier.height(IrisDimens.space16))
            SectionTitle(I18n.s(R.string.v3755_pg_manual))
            SettingsGroup {
                OutlinedTextField(
                    url, { url = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8),
                    singleLine = true,
                    label = { Text(I18n.s(R.string.v3755_pg_manual_url)) },
                    shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                )
                Divider()
                Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                    IrisButton(if (installingKey == "url") I18n.s(R.string.v3755_pg_installing) else I18n.s(R.string.v3755_pg_install_url), {
                        if (url.isBlank()) { toast(I18n.s(R.string.v3755_pg_toast_need_plugin_url)); return@IrisButton }
                        runInstall(I18n.s(R.string.v3755_pg_install_url), "url") { manager.installFromUrl(url) }
                    }, enabled = installingKey == null, modifier = Modifier.weight(1f), compact = true)
                    IrisButton(I18n.s(R.string.v3755_pg_install_local), { picker.launch(arrayOf("*/*")) }, style = IrisButtonStyle.Tonal, enabled = installingKey == null, icon = Icons.Outlined.Add, modifier = Modifier.weight(1f), compact = true)
                }
            }
            GroupFootnote(I18n.s(R.string.v3755_pg_manual_note))

            Spacer(Modifier.height(IrisDimens.space16))
        }
    }

    deleting?.let { p ->
        ConfirmDialog(
            I18n.s(R.string.v3755_pg_delete_title, p.manifest.name),
            I18n.s(R.string.v3755_pg_delete_msg),
            I18n.s(R.string.v3755_pg_uninstall), destructive = true,
            onConfirm = { manager.uninstall(p.manifest.id); toast(I18n.s(R.string.v3755_pg_delete_ok)) },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun SourceCard(st: PluginSourceState, onRefresh: () -> Unit, onDelete: () -> Unit) {
    val c = Iris.colors
    val src = st.source
    val status = when {
        src.builtin -> I18n.s(R.string.v3755_pg_source_builtin, st.items.size)
        st.loading -> I18n.s(R.string.v3755_pg_source_loading)
        st.error != null -> I18n.s(R.string.v3755_pg_source_error, st.error) + (if (st.items.isNotEmpty()) " (" + I18n.s(R.string.v3755_pg_source_error_prev, st.items.size) + ")" else "")
        st.fetchedAt > 0 -> I18n.s(R.string.v3755_pg_source_online, st.items.size)
        else -> I18n.s(R.string.v3755_pg_source_not_fetched)
    }
    SettingsGroup {
        SettingsRow(
            src.name + (if (src.official) " · " + I18n.s(R.string.v3755_pg_official) else "") + (if (src.builtin) " · " + I18n.s(R.string.v3755_pg_builtin_tag) else ""),
            subtitle = listOfNotNull(src.url.takeIf { it.isNotBlank() }, status).joinToString("\n"),
            subtitleColor = if (st.error != null) c.danger else c.textTertiary,
        )
        if (!src.builtin) {
            Divider()
            Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                IrisButton(if (st.loading) I18n.s(R.string.v3755_pg_fetching) else I18n.s(R.string.v3755_pg_refresh), onRefresh, style = IrisButtonStyle.Tonal, compact = true, enabled = !st.loading, modifier = Modifier.weight(1f))
                IrisButton(I18n.s(R.string.v3755_pg_delete), onDelete, style = IrisButtonStyle.Tonal, compact = true, destructive = true, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun CatalogCard(item: PluginCatalogItem, installedId: InstalledPlugin?, busy: Boolean, installingLabel: String?, onInstall: () -> Unit) {
    val c = Iris.colors
    val m = item.manifest
    val online = item.downloadUrl.isNotBlank()
    SettingsGroup {
        SettingsRow(
            m.name + (if (item.official) " · " + I18n.s(R.string.v3755_pg_official) else ""),
            subtitle = listOfNotNull(
                m.description.takeIf { it.isNotBlank() },
                "v${m.version}" + (if (m.author.isNotBlank()) " · ${m.author}" else "") +
                    (if (m.skills.isNotEmpty()) " · " + I18n.s(R.string.v3755_pg_contains_skills, m.skills.size) else "") +
                    (if (m.mcp.isNotEmpty()) " · " + I18n.s(R.string.v3755_pg_contains_mcp, m.mcp.size, m.mcp.joinToString(" / ") { it.name }) else ""),
                I18n.s(R.string.v3755_pg_source_label, item.sourceName.ifBlank { I18n.s(R.string.v3755_pg_source_builtin_name) }) + " · " + I18n.s(if (online) R.string.v3755_pg_online_tag else R.string.v3755_pg_builtin_tag),
                if (item.tags.isNotEmpty()) item.tags.joinToString(" ") { "#$it" } else null,
            ).joinToString("\n"),
        )
        Divider()
        Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
            Text(
                if (installedId != null) I18n.s(if (installedId.state.enabled) R.string.v3755_pg_status_installed else R.string.v3755_pg_status_installed_off) else I18n.s(R.string.v3755_pg_status_not_installed),
                style = IrisType.secondary, color = if (installedId != null) c.textTertiary else c.textSecondary,
                modifier = Modifier.weight(1f).padding(top = IrisDimens.space8),
            )
            IrisButton(
                installingLabel ?: when {
                    installedId != null -> I18n.s(R.string.v3755_pg_reinstall)
                    online -> I18n.s(R.string.v3755_pg_install_online)
                    else -> I18n.s(R.string.v3755_pg_install)
                },
                onInstall, style = IrisButtonStyle.Tonal, compact = true, enabled = !busy,
            )
        }
    }
}
