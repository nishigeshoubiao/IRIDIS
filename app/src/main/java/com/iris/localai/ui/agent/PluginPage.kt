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
import com.iris.localai.IrisApp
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
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置 › 智能体 › 插件：
 *  - 插件源：内置精选 + 可添加/删除的在线插件源（catalog.json 直链），进入页面自动在线拉取目录；
 *  - 插件市场：聚合所有源的插件，一键在线下载安装；
 *  - 已安装：启用/禁用、卸载；手动从 URL / 本地 zip/json 安装。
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
            toast(r.fold({ "$label 完成" }, { "$label 失败：${it.message ?: it.javaClass.simpleName}" }))
        }
    }

    // 进入插件页时自动拉取在线插件源（5 分钟内已成功拉过的不重复请求）
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { manager.refreshAll(force = false) } }
    }

    fun addSource() {
        val u = sourceUrl.trim()
        if (u.isBlank()) { toast("先填插件源地址"); return }
        if (addingSource) return
        addingSource = true
        scope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                val r = manager.addSource(u, sourceName)
                val src = r.getOrNull() ?: return@withContext false to (r.exceptionOrNull()?.message ?: "添加失败")
                manager.refreshSource(src.id)
                val st = manager.sourceStates.value.firstOrNull { it.source.id == src.id }
                val err = st?.error
                if (err == null) true to "插件源「${src.name}」已添加，发现 ${st?.items?.size ?: 0} 个插件"
                else false to "插件源已保存，但获取目录失败：$err"
            }
            addingSource = false
            if (ok) { sourceUrl = ""; sourceName = "" }
            toast(msg)
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runInstall("从本地安装", "local") {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("读不到文件")
            // 3.7.35：gzip 魔数的 .tgz 按 DSH 插件做轻量迁移（技能/提示词包 + MCP，JS 标记不支持）
            if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                manager.installDshTgz(bytes, "DSH 本地导入：${uri.lastPathSegment.orEmpty()}").onSuccess { p ->
                    toast("DSH 导入：${p.manifest.dshCompat.ifBlank { "done" }} · ${p.manifest.dshNote}")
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

    SubpageScaffold("插件", onBack) {
        ScrollBody {
            Spacer(Modifier.height(IrisDimens.space8))

            Text(
                "插件把「技能（SKILL.md）」「MCP 服务器预设」打包装进 IRIDIS：装好后技能出现在技能列表里，MCP 服务出现在 MCP 服务页里，可随时开关或卸载。",
                style = IrisType.secondary, color = c.textSecondary,
                modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space8),
            )

            // ---- 内置能力：联网搜索 + DSH-Genui 交互卡片（原生，无需 DSH 引擎） ----
            SectionTitle("内置能力（联网搜索 · time-sense · DSH-Genui · MCP · 技能）")
            val enabledMcp = mcpServers.count { it.enabled }
            val enabledMcpTools = mcpServers.filter { it.enabled }.sumOf { s -> s.tools.count { it.name !in s.disabledTools } }
            SettingsGroup {
                SettingsRow(
                    "联网搜索",
                    subtitle = "已内置 web_search / web_fetch（默认开启）· 可在 设置 › 智能体 › 网页搜索 切换必应（浏览器）/ 谷歌（浏览器）/ 自建 SearXNG",
                    subtitleMaxLines = 3,
                    icon = com.iris.localai.ui.icons.IrisIcons.Globe,
                )
                Divider()
                val tsMode = com.iris.localai.agent.core.TimeSenseMode.parse(agentSettings.timeSense)
                SettingsRow(
                    "时间感（time-sense）",
                    subtitle = "已内置：" + when (tsMode) {
                        com.iris.localai.agent.core.TimeSenseMode.GLOBAL -> "全局开启（所有对话）"
                        com.iris.localai.agent.core.TimeSenseMode.CHARACTER_ONLY -> "只对角色卡开启"
                        com.iris.localai.agent.core.TimeSenseMode.OFF -> "已关闭"
                    } + " · 点此设置（全局 / 只对角色卡 / 关闭）",
                    subtitleMaxLines = 3,
                    onClick = { showTimeSense = true },
                    trailing = { Chevron() },
                    icon = com.iris.localai.ui.icons.IrisIcons.Globe,
                )
                Divider()
                SettingsRow(
                    "DSH-Genui 交互卡片",
                    subtitle = "已内置 GenUI 渲染与提示词：直接生成表单、图表、计算器、看板等可交互卡片，按钮和表单回传原对话",
                    subtitleMaxLines = 3,
                    icon = com.iris.localai.ui.icons.IrisIcons.Plug,
                )
                Divider()
                SettingsRow(
                    "图片理解（纯文本模型识图）",
                    subtitle = com.iris.localai.agent.vision.VisionConfig.status(context) + " · 点此配置",
                    subtitleMaxLines = 3,
                    onClick = { showVision = true },
                    trailing = { Chevron() },
                    icon = com.iris.localai.ui.icons.IrisIcons.Plug,
                )
                Divider()
                SettingsRow(
                    "MCP 服务",
                    subtitle = if (mcpServers.isEmpty()) "还没有 MCP 服务 · 点此添加"
                    else "已启用 $enabledMcp/${mcpServers.size} 个服务 · $enabledMcpTools 个工具",
                    onClick = { showMcp = true },
                    trailing = { Chevron() },
                )
                Divider()
                SettingsRow(
                    "软件技能",
                    subtitle = "${skills.size} 个可用（内置 + 已装插件 + 自装）" + if (showSkillsList) "" else " · 点此展开",
                    subtitleMaxLines = 2,
                    onClick = { showSkillsList = !showSkillsList },
                    trailing = { Chevron() },
                )
                if (showSkillsList) {
                    Divider()
                    if (skills.isEmpty()) {
                        SettingsRow("暂无技能", subtitle = "安装插件或把自己的 SKILL.md 放到 IRIDIS/skills")
                    } else {
                        skills.forEachIndexed { i, sk ->
                            if (i > 0) Divider()
                            SettingsRow(sk.name, subtitle = sk.description.ifBlank { "—" }, subtitleMaxLines = 2)
                        }
                    }
                }
                Divider()
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8),
                    verticalArrangement = Arrangement.spacedBy(IrisDimens.space8),
                ) {
                    IrisButton("DSH 插件市场（轻量兼容 · .tgz 技能/MCP 迁移）", { showDshLite = true }, style = IrisButtonStyle.Tonal, compact = true, modifier = Modifier.fillMaxWidth())
                }
            }
            GroupFootnote("DSH 插件已改为纯轻量兼容：不再内置 DSH 引擎，不下载 331MB 运行时，也不执行 DSH 插件的 JS 代码。联网搜索和 DSH-Genui 卡片已直接内置在 IRIDIS 原生对话中；DSH 市场里的技能/提示词包与远程 MCP 可通过轻量兼容导入。")

            // ---- 插件源 ----
            SectionTitle("插件源（${sourceStates.size}）")
            Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                IrisButton(if (refreshingAll) "刷新中…" else "刷新全部在线源", {
                    if (refreshingAll) return@IrisButton
                    refreshingAll = true
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { manager.refreshAll(force = true) } }
                        refreshingAll = false
                        val failed = manager.sourceStates.value.count { it.error != null && !it.source.builtin }
                        toast(if (failed == 0) "插件源已刷新" else "刷新完成，$failed 个源获取失败")
                    }
                }, style = IrisButtonStyle.Tonal, compact = true, enabled = !refreshingAll)
                if (!hasDefaultSource) {
                    IrisButton("恢复内置源", {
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
                    toast("已删除插件源「${src.name}」")
                }
            }
            SettingsGroup {
                Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                    OutlinedTextField(
                        sourceName, { sourceName = it },
                        modifier = Modifier.weight(1f), singleLine = true,
                        label = { Text("名称（可选）") }, shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                }
                Divider()
                OutlinedTextField(
                    sourceUrl, { sourceUrl = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space4),
                    singleLine = true,
                    label = { Text("插件源地址（catalog.json 直链 / GitHub 仓库）") },
                    shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8)) {
                    IrisButton(if (addingSource) "获取中…" else "添加插件源", { addSource() }, enabled = !addingSource, modifier = Modifier.fillMaxWidth())
                }
            }
            GroupFootnote("插件源是一个在线 catalog.json（plugins 数组，每项含 manifest 和 downloadUrl）。添加后会自动拉取目录；点「下载安装」时直接从源下载最新插件包。第三方源由提供者维护，请确认来源可信。")

            // ---- 插件市场 ----
            GroupGapSpacer()
            SectionTitle("插件市场（${market.size}）")
            if (market.isEmpty()) {
                Text(
                    if (sourceStates.any { it.source.builtin.not() && it.loading }) "正在获取在线插件目录…" else "暂无可用插件。请检查插件源地址，或点上面的「刷新全部在线源」。",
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
                    installingLabel = if (installingKey == key) (if (item.downloadUrl.isNotBlank()) "下载安装中…" else "安装中…") else null,
                    onInstall = {
                        runInstall("安装「${item.manifest.name}」", key) { manager.installFromSource(item) }
                    },
                )
            }
            GroupFootnote("显示内置精选和所有在线插件源；在线插件会在点击安装时下载最新包并覆盖重装。")

            // ---- 已安装 ----
            GroupGapSpacer()
            SectionTitle("已安装的插件（${installed.size}）")
            if (installed.isEmpty()) {
                Text("还没有安装插件。可以从上面的插件市场一键安装。", style = IrisType.secondary, color = c.textTertiary,
                    modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space16))
            }
            installed.forEach { p ->
                SettingsGroup {
                    SwitchRow(
                        "${p.manifest.name}  v${p.manifest.version}", p.state.enabled,
                        subtitle = listOfNotNull(
                            p.manifest.description.takeIf { it.isNotBlank() },
                            "来源：${p.state.source}",
                            when (p.manifest.dshCompat) {
                                "partial" -> "DSH 部分兼容（JS 逻辑不支持）"
                                "unsupported" -> "不支持（DSH JS 插件）"
                                "compatible" -> "DSH 轻量兼容（技能 / MCP）"
                                else -> null
                            },
                            p.manifest.dshNote.takeIf { it.isNotBlank() && p.manifest.dshCompat.isNotBlank() },
                        ).joinToString("\n"),
                    ) { on -> manager.setEnabled(p.manifest.id, on) }
                    Divider()
                    SettingsRow(
                        "包含内容",
                        subtitle = "技能 ${p.skills.size} 个" + (if (p.manifest.mcp.isNotEmpty()) " · MCP ${p.manifest.mcp.size} 个（${p.manifest.mcp.joinToString("、") { it.name }}）" else ""),
                    )
                    Divider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                        if (p.manifest.mcp.isNotEmpty()) {
                            IrisButton("回设置页填 MCP Token", {
                                agent.plugins.setEnabled(p.manifest.id, true)
                                onBack()
                            }, style = IrisButtonStyle.Tonal, compact = true, modifier = Modifier.weight(1.4f))
                        }
                        IrisButton("卸载", { deleting = p }, style = IrisButtonStyle.Tonal, compact = true, destructive = true, modifier = Modifier.weight(1f))
                    }
                }
            }
            GroupFootnote("启用/禁用插件会同步开关它带的技能和 MCP 服务；卸载会连同它的 MCP 服务器一起删除。")

            // ---- 手动安装 ----
            GroupGapSpacer()
            SectionTitle("手动安装")
            OutlinedTextField(
                url, { url = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter),
                singleLine = true,
                label = { Text("插件地址（plugin.json 或 .zip 直链）") },
                shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
            )
            Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                IrisButton(if (installingKey == "url") "安装中…" else "从 URL 安装", {
                    if (url.isBlank()) { toast("先填插件地址"); return@IrisButton }
                    runInstall("从 URL 安装", "url") { manager.installFromUrl(url) }
                }, enabled = installingKey == null, modifier = Modifier.weight(1f))
                IrisButton("本地文件 (.zip/.json/.tgz)", { picker.launch(arrayOf("*/*")) }, style = IrisButtonStyle.Tonal, enabled = installingKey == null, icon = Icons.Outlined.Add, modifier = Modifier.weight(1f))
            }
            GroupFootnote("自定义插件格式：文件夹或 zip 根目录放 plugin.json（id / name / version / description / skills[] / mcp[]），skills 会自动写成 SKILL.md，mcp 会加到 MCP 服务。也支持直接导入 DSH 的 .tgz 插件包：自动迁移 SKILL.md 技能与远程 MCP，DSH JS 逻辑不执行并标记为不支持。")

            Spacer(Modifier.height(IrisDimens.space16))
        }
    }

    deleting?.let { p ->
        ConfirmDialog(
            "卸载插件「${p.manifest.name}」？",
            "会删除它的技能，并移除它添加的 MCP 服务器。",
            "卸载", destructive = true,
            onConfirm = { manager.uninstall(p.manifest.id); toast("已卸载") },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun GroupGapSpacer() {
    Spacer(Modifier.height(IrisDimens.space16))
}

@Composable
private fun SourceCard(st: PluginSourceState, onRefresh: () -> Unit, onDelete: () -> Unit) {
    val c = Iris.colors
    val src = st.source
    val status = when {
        src.builtin -> "内置 · ${st.items.size} 个插件（随 APK 提供，离线可用）"
        st.loading -> "正在获取在线目录…"
        st.error != null -> "获取失败：${st.error}" + (if (st.items.isNotEmpty()) "（显示上次结果 ${st.items.size} 个）" else "")
        st.fetchedAt > 0 -> "在线 · ${st.items.size} 个插件"
        else -> "尚未获取，点「刷新」在线拉取"
    }
    SettingsGroup {
        SettingsRow(
            src.name + (if (src.official) " · 官方" else "") + (if (src.builtin) " · 内置" else ""),
            subtitle = listOfNotNull(src.url.takeIf { it.isNotBlank() }, status).joinToString("\n"),
            subtitleColor = if (st.error != null) c.danger else c.textTertiary,
        )
        if (!src.builtin) {
            Divider()
            Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                IrisButton(if (st.loading) "获取中…" else "刷新", onRefresh, style = IrisButtonStyle.Tonal, compact = true, enabled = !st.loading, modifier = Modifier.weight(1f))
                IrisButton("删除", onDelete, style = IrisButtonStyle.Tonal, compact = true, destructive = true, modifier = Modifier.weight(1f))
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
            m.name + (if (item.official) " · 官方" else ""),
            subtitle = listOfNotNull(
                m.description.takeIf { it.isNotBlank() },
                "v${m.version}" + (if (m.author.isNotBlank()) " · ${m.author}" else "") +
                    (if (m.skills.isNotEmpty()) " · 技能 ${m.skills.size}" else "") +
                    (if (m.mcp.isNotEmpty()) " · MCP ${m.mcp.size}" else ""),
                "来源：${item.sourceName.ifBlank { "内置精选" }}" + (if (online) " · 在线下载" else " · 内置"),
                if (item.tags.isNotEmpty()) item.tags.joinToString(" ") { "#$it" } else null,
            ).joinToString("\n"),
        )
        Divider()
        Row(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
            Text(
                if (installedId != null) "已安装" + (if (!installedId.state.enabled) "（已停用）" else "") else "未安装",
                style = IrisType.secondary, color = if (installedId != null) c.textTertiary else c.textSecondary,
                modifier = Modifier.weight(1f).padding(top = IrisDimens.space8),
            )
            IrisButton(
                installingLabel ?: when {
                    installedId != null -> "重新安装"
                    online -> "下载安装"
                    else -> "安装"
                },
                onInstall, style = IrisButtonStyle.Tonal, compact = true, enabled = !busy,
            )
        }
    }
}
