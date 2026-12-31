package com.iris.localai.ui.videogen

import android.content.Intent
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.ui.components.AdvancedFold
import com.iris.localai.ui.components.ConfirmDialog
import com.iris.localai.ui.components.GroupFootnote
import com.iris.localai.ui.components.InlineError
import com.iris.localai.ui.components.IrisButton
import com.iris.localai.ui.components.IrisButtonStyle
import com.iris.localai.ui.components.IrisProgressBar
import com.iris.localai.ui.components.SectionTitle
import com.iris.localai.ui.components.SettingsGroup
import com.iris.localai.ui.components.SliderRow
import com.iris.localai.ui.components.SubpageScaffold
import com.iris.localai.ui.imagegen.Field
import com.iris.localai.ui.imagegen.ModelChip
import com.iris.localai.ui.imagegen.Pill
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisType
import com.iris.localai.videogen.VideoCatalog
import java.io.File
import kotlinx.coroutines.delay

private data class VideoSize(val label: String, val w: Int, val h: Int)

/**
 * 3.7.205 AI 视频页（按用户要求替换为 MobiInfer 0.5.16.1 官方视频管线）：
 * - MiniMax-H3 pi-H3 1.5 Q4（带声音）：下载后用 MobiInfer libimagegen.so + libstable-diffusion.so 直接生成带人声/音效/音乐的 MP4；
 * - 原 Wan 2.2 Turbo 5B / Wan 2.2 14B(I2V) / Nightmare FastH3 / Neodragon 已移除；
 * - 本地生图模型（Z-Image Turbo / SD1.5）：生成两张关键帧并运镜成 MP4 的轻量动画。
 */
@Composable
fun VideoGenScreen(onBack: () -> Unit, onOpenImageGen: () -> Unit, vm: VideoGenViewModel = viewModel()) {
    val s by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // 3.7.208：每次进入视频页重新扫描 workspace/videos，聊天里刚生成的视频也会出现在历史里。
    LaunchedEffect(Unit) { vm.refresh() }
    val selected = vm.selectedModel(s)
    val direct = selected != null && VideoCatalog.canRunInApp(selected.id)
    val nightmareOnly = selected != null && VideoCatalog.isNightmareOnly(selected.id)
    val engine = vm.engineModel(s)
    val pickInit = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(vm::pickInitImage)
    }
    val keyframeSizes = remember {
        listOf(
            VideoSize("1:1 · 512×512", 512, 512), VideoSize("3:2 · 768×512", 768, 512),
            VideoSize("16:10 · 512×320", 512, 320), VideoSize("1:1 · 768×768", 768, 768),
        )
    }
    val directSizes = remember {
        listOf(VideoSize("512×288 · 16:9（官方固定规格）", 512, 288))
    }

    fun share(path: String) {
        runCatching {
            val f = File(path)
            val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", f)
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(i, "分享 AI 视频"))
        }
    }

    // 非商用 / 地区限制许可模型（MiniMax H3）首次下载前确认
    s.licenseAsk?.let { id ->
        val m = VideoCatalog.all().firstOrNull { it.id == id }
        if (m != null) ConfirmDialog(
            title = I18n.s(R.string.ig268_license_title),
            message = I18n.s(R.string.ig268_license_msg, m.name, m.licenseUrl),
            confirmText = I18n.s(R.string.ig268_agree),
            onConfirm = { vm.acceptLicense(true) }, onDismiss = { vm.acceptLicense(false) }, destructive = false,
        )
    }

    Box(Modifier.fillMaxSize()) {
        SubpageScaffold("AI 视频", onBack, scrollUnder = false) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(104.dp),
                modifier = Modifier.fillMaxSize().imePadding().navigationBarsPadding(),
                contentPadding = PaddingValues(bottom = IrisDimens.space32),
                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6),
                verticalArrangement = Arrangement.spacedBy(IrisDimens.space6),
            ) {
                full { SectionTitle("视频模型") }
                full {
                    GroupFootnote(
                        "MiniMax-H3 pi-H3 1.5 Q4（带声音）来自 MobiInfer v0.5.16.1 官方视频管线：下载后可直接在 IRIDIS 里生成 512×288（16:9 固定）· 4.5/6.6 秒 · 24fps 的带音频 MP4" +
                            "（2 步蒸馏 · CFG 1.0；DiT/VAE 走骁龙 Hexagon NPU，Qwen3-VL 文本编码器走 CPU，音频 VAE + ClipProj + 2-step adapter 一起加载）。" +
                            "原 Wan 2.2 Turbo 5B / Wan 2.2 14B(I2V) / Nightmare FastH3 / Neodragon 已全部移除。" +
                            "本页下方仍可用本地生图模型（Z-Image Turbo / SD1.5）生成简单关键帧动画。"
                    )
                }
                full {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = IrisDimens.groupGutter)
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
                    ) {
                        for (m0 in VideoCatalog.all()) {
                            val isSource = VideoCatalog.isSourceOnly(m0.id)
                            val m = if (isSource) m0 else m0.copy(note = "在生图页下载 · " + m0.note)
                            val downloaded = if (isSource) m0.id in s.downloadedVideo else m0.id in s.downloadedImages
                            ModelChip(
                                m = m, selected = m0.id == s.selectedId, downloaded = downloaded,
                                dl = s.downloads[m0.id],
                                onClick = { vm.select(m0) },
                                onDownload = { if (isSource) vm.downloadVideo(m0) else onOpenImageGen() },
                                onCancel = { vm.cancelDownload(m0) },
                                onDelete = { if (isSource) vm.deleteVideo(m0) },
                                canDelete = isSource,
                            )
                        }
                    }
                }
                full {
                    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter)) {
                        Text("模型目录：${s.modelsDir.ifBlank { "加载中…" }}", style = IrisType.caption, color = Iris.colors.textTertiary)
                        if (s.migrating) {
                            Spacer(Modifier.height(IrisDimens.space4))
                            Text("正在自动迁移旧目录里已下载的视频模型到公共目录…", style = IrisType.caption, color = Iris.colors.accent)
                        }
                    }
                }

                when {
                    nightmareOnly -> {
                        full { SectionTitle("模型说明") }
                        full {
                            SettingsGroup {
                                Column(Modifier.fillMaxWidth().padding(IrisDimens.rowPadding)) {
                                    Text(selected!!.name + " · " + sourceSummary(selected.id), style = IrisType.row, color = Iris.colors.text)
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(sourceLongNote(selected.id), style = IrisType.caption, color = Iris.colors.textSecondary)
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(
                                        "Neodragon 是 Nightmare 的 QNN 多图流水线，IRIDIS 暂未接入，只能下载；" +
                                            "MiniMax H3（带声音）与 Wan 2.2 已可在本页直接生成。",
                                        style = IrisType.caption, color = Iris.colors.warning,
                                    )
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(
                                        "当前状态：" + if (selected.id in s.downloadedVideo) "已下载完整" else if (s.downloads[selected.id] is com.iris.localai.imagegen.ImageDl.Failed) "下载失败（点卡片重试）" else if (s.downloads[selected.id] != null) "下载中…" else "未下载",
                                        style = IrisType.caption, color = Iris.colors.accent,
                                    )
                                    if (selected.licenseNote.isNotBlank()) {
                                        Spacer(Modifier.height(IrisDimens.space6))
                                        Text("许可：" + selected.licenseNote, style = IrisType.caption, color = Iris.colors.textTertiary)
                                    }
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(
                                        "文件保存位置：${s.modelsDir}${File.separator}${selected.id}（下载源：Hugging Face / hf-mirror）",
                                        style = IrisType.caption, color = Iris.colors.textTertiary,
                                    )
                                }
                            }
                        }
                    }

                    direct -> {
                        val m = selected!!
                        val downloaded = m.id in s.downloadedVideo
                        val maxSec = VideoCatalog.directMaxSeconds(m.id)
                        val needsInit = VideoCatalog.needsInitImage(m.id)

                        full { SectionTitle("模型说明") }
                        full {
                            SettingsGroup {
                                Column(Modifier.fillMaxWidth().padding(IrisDimens.rowPadding)) {
                                    Text(m.name + " · " + sourceSummary(m.id), style = IrisType.row, color = Iris.colors.text)
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(sourceLongNote(m.id), style = IrisType.caption, color = Iris.colors.textSecondary)
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(
                                        "推理方式：MobiInfer v0.5.16.1 官方视频管线（libimagegen.so + libstable-diffusion.so）· DiT/视频 VAE 在骁龙 Hexagon NPU 上跑，Qwen3-VL-4B 文本编码器在 CPU，音频 VAE + ClipProj + pi-H3 2-step adapter 一起加载（2 步蒸馏 · CFG 1.0 · maxVram=4），输出带人声/音效/音乐的视频。",
                                        style = IrisType.caption, color = Iris.colors.accent,
                                    )
                                    if (m.licenseNote.isNotBlank()) {
                                        Spacer(Modifier.height(IrisDimens.space6))
                                        Text("许可：" + m.licenseNote, style = IrisType.caption, color = Iris.colors.warning)
                                    }
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(
                                        if (downloaded) "当前状态：已下载完整，可直接生成"
                                        else "当前状态：未下载完整 —— 请先点上方卡片上的「下载」（支持断点续传和换源重试）",
                                        style = IrisType.caption, color = if (downloaded) Iris.colors.success else Iris.colors.warning,
                                    )
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(
                                        "文件保存位置：${s.modelsDir}${File.separator}${m.id}",
                                        style = IrisType.caption, color = Iris.colors.textTertiary,
                                    )
                                }
                            }
                        }

                        full { SectionTitle("提示词") }
                        full {
                            SettingsGroup {
                                Field(s.prompt, "正向提示词", minLines = 3) { v -> vm.edit { it.copy(prompt = v) } }
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = IrisDimens.rowPadding),
                                    horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6),
                                ) {
                                    Pill("补画质词", selected = false, onClick = vm::addQuality)
                                    Pill("补镜头词", selected = false, onClick = vm::addCamera)
                                }
                                Column(Modifier.fillMaxWidth().padding(vertical = IrisDimens.space12)) {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding)) {
                                        Text("时长", style = IrisType.row, color = Iris.colors.text)
                                        Spacer(Modifier.height(IrisDimens.space6))
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6)) {
                                            for (f in VideoCatalog.H3_FRAMES) {
                                                val label = "%.1f 秒 · %d 帧%s".format(f / 24f, f, if (f == 158) "（默认）" else "")
                                                Pill(label, selected = s.frames == f) { vm.setDurationFrames(f) }
                                            }
                                        }
                                        Spacer(Modifier.height(IrisDimens.space8))
                                        Text("分辨率 / 比例", style = IrisType.row, color = Iris.colors.text)
                                        Spacer(Modifier.height(IrisDimens.space6))
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6)) {
                                            for (o in directSizes) {
                                                Pill(o.label, selected = s.width == o.w && s.height == o.h) {
                                                    vm.setSize(o.w, o.h)
                                                }
                                            }
                                        }
                                        Spacer(Modifier.height(IrisDimens.space4))
                                        Text(
                                            "pi-H3 1.5 官方只提供 512×288（16:9 · 24fps）这一个分辨率/比例，改其它尺寸会超出模型训练规格导致画面崩坏，所以锁定为官方规格；时长可选官方 4.5 秒（107 帧）或 6.6 秒（158 帧）。",
                                            style = IrisType.caption, color = Iris.colors.textTertiary,
                                        )
                                    }
                                    Spacer(Modifier.height(IrisDimens.space8))
                                    Text(
                                        "输出：${s.width}×${s.height} · ${s.frames} 帧 · 24fps · %.1f 秒 · 2 步蒸馏 · CFG 1.0 · 带人声/音效/音乐".format(s.frames / 24f),
                                        style = IrisType.caption, color = Iris.colors.textSecondary,
                                        modifier = Modifier.padding(horizontal = IrisDimens.rowPadding),
                                    )
                                    Spacer(Modifier.height(IrisDimens.space4))
                                    Text(
                                        "画质提示：本地 pi-H3 1.5 Q4 是 2 步蒸馏 · 512×288 · 4bit 模型，和云端完整 H3（1080P/多步/高精度）不是同一画质档位；提示词按「主体 + 动作 + 场景 + 镜头运动 + 光线/风格」写具体更接近官方示例。CFG 1.0 时反向提示词不参与计算，已隐藏。",
                                        style = IrisType.caption, color = Iris.colors.textTertiary,
                                        modifier = Modifier.padding(horizontal = IrisDimens.rowPadding),
                                    )
                                }
                                AdvancedFold("videogen-direct-adv") {
                                    Field(
                                        s.seed, "种子", number = true, placeholder = "留空随机", trailingText = "随机",
                                        onTrailing = if (s.seed.isBlank()) null else ({ vm.edit { it.copy(seed = "") } }),
                                    ) { v -> vm.edit { it.copy(seed = v.filter(Char::isDigit).take(18)) } }
                                    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8)) {
                                        Text(
                                            "MiniMax-H3 pi-H3 1.5 仅支持骁龙 Hexagon NPU（HTP v79+，8 Elite 及以上；建议 16GB 内存）：DiT / 视频 VAE 在 NPU，Qwen3-VL 文本编码器在 CPU；不支持 CPU 兼容模式。",
                                            style = IrisType.caption, color = Iris.colors.textTertiary,
                                        )
                                    }
                                }
                            }
                        }

                        full {
                            Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space12)) {
                                Text(
                                    (if (s.running) "正在生成：" else "将使用：") +
                                        "${m.name} · 本机直接生成（MobiInfer pi-H3 · NPU · 带声音）",
                                    style = IrisType.caption, color = Iris.colors.accent,
                                    modifier = Modifier.padding(bottom = IrisDimens.space6),
                                )
                                if (!downloaded) {
                                    Text("模型还没下载完整，请先点上方模型卡片上的「下载」。", style = IrisType.caption, color = Iris.colors.warning, modifier = Modifier.padding(bottom = IrisDimens.space6))
                                }
                                if (s.running) {
                                    // 3.7.208：pi-H3 走 0..100% 的平滑估算进度（原生无逐帧回调），并显示已运行时间；
                                    // 关键帧动画仍按 step/total。
                                    val frac = if (m.id == VideoCatalog.MINIMAX_H3_PI15.id) s.progress.coerceIn(0f, 1f)
                                        else if (s.total > 0) s.step.toFloat() / s.total else null
                                    val startedAt = s.startedAt
                                    val live = m.id == VideoCatalog.MINIMAX_H3_PI15.id && startedAt > 0
                                    val now by produceState(System.currentTimeMillis(), s.running, startedAt) {
                                        while (s.running && startedAt > 0) {
                                            value = System.currentTimeMillis()
                                            delay(500)
                                        }
                                    }
                                    val elapsed = if (live) ((now - startedAt) / 1000).coerceAtLeast(0) else 0
                                    IrisProgressBar(frac)
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    if (live) {
                                        val pct = (s.progress.coerceIn(0f, 1f) * 100).toInt()
                                        Text(
                                            "$pct% · 已运行 ${elapsed / 60} 分 ${elapsed % 60} 秒 · 本地 NPU 无逐步回调，进度按耗时估算",
                                            style = IrisType.caption.copy(fontFeatureSettings = "tnum"), color = Iris.colors.textSecondary,
                                        )
                                        Spacer(Modifier.height(IrisDimens.space2))
                                    }
                                    Text(s.status.ifBlank { "生成中…" }, style = IrisType.caption.copy(fontFeatureSettings = "tnum"), color = Iris.colors.textSecondary)
                                    Spacer(Modifier.height(IrisDimens.space8))
                                    IrisButton("取消", onClick = vm::cancel, modifier = Modifier.fillMaxWidth(), style = IrisButtonStyle.Tonal, icon = com.iris.localai.ui.icons.IrisIcons.Stop)
                                } else {
                                    IrisButton(
                                        if (downloaded) "生成视频" else "生成视频（请先下载模型）",
                                        onClick = vm::generate, modifier = Modifier.fillMaxWidth(),
                                        icon = com.iris.localai.ui.icons.IrisIcons.Spark, enabled = vm.canGenerate(s),
                                    )
                                }
                                InlineError(s.error, Modifier.padding(top = IrisDimens.space8), style = IrisType.secondary)
                                if (!s.running && s.status.isNotBlank()) Text(s.status, style = IrisType.caption, color = Iris.colors.textSecondary, modifier = Modifier.padding(top = IrisDimens.space6))
                            }
                        }
                    }

                    else -> {
                        full { SectionTitle("提示词") }
                        full {
                            SettingsGroup {
                                Field(s.prompt, "正向提示词", minLines = 3) { v -> vm.edit { it.copy(prompt = v) } }
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = IrisDimens.rowPadding),
                                    horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6),
                                ) {
                                    Pill("补画质词", selected = false, onClick = vm::addQuality)
                                    Pill("补负面词", selected = s.negative.isNotBlank(), onClick = vm::addNegative)
                                }
                                Column(Modifier.fillMaxWidth().padding(vertical = IrisDimens.space12)) {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding)) {
                                        Text("分辨率", style = IrisType.row, color = Iris.colors.text)
                                        Spacer(Modifier.height(IrisDimens.space6))
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6)) {
                                            for (o in keyframeSizes) {
                                                Pill(o.label, selected = s.width == o.w && s.height == o.h) {
                                                    vm.setSize(o.w, o.h)
                                                }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    SliderRow("帧率", s.fps.toFloat(), 8f..30f, "${s.fps}fps", steps = 21) { v ->
                                        vm.edit { it.copy(fps = v.toInt().coerceIn(8, 30)) }
                                    }
                                    SliderRow("帧数", s.frames.toFloat(), 16f..360f, "${s.frames} 帧", steps = 86) { v ->
                                        vm.edit { it.copy(frames = ((v.toInt() / 4) * 4).coerceIn(8, 600)) }
                                    }
                                    Text(
                                        "输出：${s.width}×${s.height} · ${s.frames} 帧 · %.1f 秒 · ${s.fps}fps（拖动帧数/帧率可改时长与帧数）".format(s.frames.toFloat() / s.fps.coerceAtLeast(1)),
                                        style = IrisType.caption, color = Iris.colors.textSecondary,
                                        modifier = Modifier.padding(horizontal = IrisDimens.rowPadding),
                                    )
                                }
                                AdvancedFold("videogen-adv") {
                                    Field(s.negative, "反向提示词", minLines = 2) { v -> vm.edit { it.copy(negative = v) } }
                                    SliderRow("步数", s.steps.toFloat(), 4f..20f, s.steps.toString(), steps = 16) { v ->
                                        vm.edit { it.copy(steps = v.toInt()) }
                                    }
                                    SliderRow("CFG", s.cfg, 1f..10f, "%.1f".format(s.cfg), steps = 18) { v ->
                                        vm.edit { it.copy(cfg = (v * 2).toInt() / 2f) }
                                    }
                                    Field(
                                        s.seed, "种子", number = true, placeholder = "留空随机", trailingText = "随机",
                                        onTrailing = if (s.seed.isBlank()) null else ({ vm.edit { it.copy(seed = "") } }),
                                    ) { v -> vm.edit { it.copy(seed = v.filter(Char::isDigit).take(18)) } }
                                    Text(
                                        "输出：${s.width}×${s.height} · ${s.frames} 帧 · %.1f 秒 · ${s.fps}fps（2 张关键帧自动运镜）".format(s.frames.toFloat() / s.fps.coerceAtLeast(1)),
                                        style = IrisType.caption, color = Iris.colors.textSecondary,
                                        modifier = Modifier.padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8),
                                    )
                                }
                            }
                        }

                        full {
                            Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space12)) {
                                Text(
                                    (if (s.running) "正在生成：" else "将使用：") +
                                        (engine?.name ?: "未下载本地生图模型") + " · 本地关键帧动画",
                                    style = IrisType.caption, color = Iris.colors.accent,
                                    modifier = Modifier.padding(bottom = IrisDimens.space6),
                                )
                                if (engine == null) {
                                    Text("请先到生图页下载 Z-Image Turbo（NPU）或 SD1.5（NPU）做关键帧动画。", style = IrisType.caption, color = Iris.colors.textSecondary, modifier = Modifier.padding(bottom = IrisDimens.space6))
                                }
                                if (s.running) {
                                    val frac = if (s.total > 0) s.step.toFloat() / s.total else null
                                    IrisProgressBar(frac)
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(s.status.ifBlank { "生成中…" }, style = IrisType.caption.copy(fontFeatureSettings = "tnum"), color = Iris.colors.textSecondary)
                                    Spacer(Modifier.height(IrisDimens.space8))
                                    IrisButton("取消", onClick = vm::cancel, modifier = Modifier.fillMaxWidth(), style = IrisButtonStyle.Tonal, icon = com.iris.localai.ui.icons.IrisIcons.Stop)
                                } else {
                                    IrisButton(
                                        "生成", onClick = vm::generate, modifier = Modifier.fillMaxWidth(),
                                        icon = com.iris.localai.ui.icons.IrisIcons.Spark, enabled = vm.canGenerate(s),
                                    )
                                }
                                InlineError(s.error, Modifier.padding(top = IrisDimens.space8), style = IrisType.secondary)
                                if (!s.running && s.status.isNotBlank()) Text(s.status, style = IrisType.caption, color = Iris.colors.textSecondary, modifier = Modifier.padding(top = IrisDimens.space6))
                            }
                        }
                    }
                }

                s.resultPath?.let { path ->
                    full(key = "result") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter)) {
                            key(path) {
                                AndroidView(
                                    factory = { v ->
                                        VideoView(v).apply {
                                            setVideoPath(path)
                                            setOnPreparedListener { mp -> mp.isLooping = true; start() }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)).background(Color.Black),
                                )
                            }
                            Spacer(Modifier.height(IrisDimens.space8))
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
                            ) {
                                IrisButton("分享视频", { share(path) }, icon = com.iris.localai.ui.icons.IrisIcons.Share, style = IrisButtonStyle.Tonal, compact = true)
                                IrisButton("重新生成", { vm.edit { it.copy(resultPath = null, error = null, status = "") }; vm.generate() }, icon = com.iris.localai.ui.icons.IrisIcons.Retry, style = IrisButtonStyle.Tonal, compact = true)
                                IrisButton("删除视频", { vm.deleteResult(path) }, icon = com.iris.localai.ui.icons.IrisIcons.Trash, style = IrisButtonStyle.Tonal, compact = true)
                            }
                            Text("文件：${File(path).name}", style = IrisType.caption, color = Iris.colors.textTertiary, modifier = Modifier.padding(top = IrisDimens.space6))
                        }
                    }
                }

                if (s.history.isNotEmpty()) {
                    full { SectionTitle("历史") }
                    s.history.forEach { path ->
                        full(key = path) {
                            SettingsGroup {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(File(path).name, style = IrisType.caption, color = Iris.colors.text, modifier = Modifier.weight(1f))
                                    IrisButton("播放", { vm.edit { it.copy(resultPath = path) } }, style = IrisButtonStyle.Text, compact = true)
                                    IrisButton("分享", { share(path) }, style = IrisButtonStyle.Text, compact = true)
                                    IrisButton("删除", { vm.deleteResult(path) }, style = IrisButtonStyle.Text, compact = true)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun sourceSummary(id: String): String = when (id) {
    VideoCatalog.MINIMAX_H3_PI15.id -> "512×288 · 4.5/6.6 秒 · 24fps · 带声音 · 可直接生成"
    else -> "512×288 · 6.6 秒（158 帧）· 24fps · 带声音 · 可直接生成"
}

private fun sourceLongNote(id: String): String = when (id) {
    VideoCatalog.MINIMAX_H3_PI15.id -> "MobiInfer v0.5.16.1 官方 2-step 视频+音频打包：Qwen3-VL-4B 文本编码器 + 音频 VAE + ClipProj + pi-H3 1.5 adapter 全部随模型下载，直接生成 512×288 · 24fps · 4.5 秒（107 帧）/ 6.6 秒（158 帧）带声 MP4。"
    else -> "MobiInfer v0.5.16.1 官方 2-step 视频+音频打包：直接生成 512×288 · 158 帧 · 24fps 的带声 MP4。"
}

private fun LazyGridScope.full(key: Any? = null, content: @Composable androidx.compose.foundation.lazy.grid.LazyGridItemScope.() -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }