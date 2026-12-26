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
import androidx.compose.runtime.getValue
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

private data class VideoSize(val label: String, val w: Int, val h: Int)

/**
 * 3.7.122 AI 视频页：
 * - Wan 2.2 Turbo 5B / Wan 2.2 14B（I2V）：下载后在 IRIDIS 内直接生成 MP4（libstable-diffusion.so 视频 C API，NPU 优先、可切 CPU）；
 * - MiniMax H3（带声音）：下载后用 Nightmare libdit_engine.so（ABI 111）直接生成带人声/音效/音乐的 MP4（仅 NPU）；
 * - Neodragon：只提供模型下载（Nightmare QNN 多图流水线，IRIDIS 未接入）；
 * - 本地生图模型（Z-Image Turbo / SD1.5）：生成两张关键帧并运镜成 MP4 的轻量动画。
 */
@Composable
fun VideoGenScreen(onBack: () -> Unit, onOpenImageGen: () -> Unit, vm: VideoGenViewModel = viewModel()) {
    val s by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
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
        when (selected?.id) {
            VideoCatalog.WAN22_14B_I2V.id -> listOf(
                VideoSize("竖屏 480×832", 480, 832), VideoSize("横屏 832×480", 832, 480),
                VideoSize("方形 480×480", 480, 480), VideoSize("小竖屏 480×640", 480, 640),
            )
            VideoCatalog.MINIMAX_H3_FAST.id -> listOf(
                VideoSize("横屏 832×480", 832, 480), VideoSize("方形 384×384（可 5.2 秒）", 384, 384),
                VideoSize("竖屏 480×832", 480, 832), VideoSize("小横屏 640×480", 640, 480),
                VideoSize("小竖屏 480×640", 480, 640),
            )
            else -> listOf(
                VideoSize("横屏 832×480", 832, 480), VideoSize("竖屏 480×832", 480, 832),
                VideoSize("小横屏 640×480", 640, 480), VideoSize("小竖屏 480×640", 480, 640),
            )
        }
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
                        "Wan 2.2 Turbo 5B / Wan 2.2 14B（I2V）和 MiniMax H3（带声音）下载后可直接在 IRIDIS 里生成 MP4" +
                            "（4 步蒸馏；Wan 优先骁龙 NPU、失败可切 CPU，MiniMax H3 走 Nightmare libdit_engine.so 的 NPU + 音频 VAE，输出带声音视频）；" +
                            "仅 Neodragon 还需要 Nightmare 的 QNN 多图流水线，目前只提供下载。" +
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
                                        if (m.id == VideoCatalog.MINIMAX_H3_FAST.id)
                                            "推理方式：Nightmare libdit_engine.so（ABI 111）· dit/vae/音频 VAE/ClipProj 在 NPU 上跑，Qwen3-VL 文本编码器在 CPU（4 步蒸馏 · CFG 1.0），输出带人声/音效/音乐的视频。"
                                        else "推理方式：IRIDIS 内置 libstable-diffusion.so 视频引擎（4 步蒸馏 · CFG 1.0 · 骁龙 NPU 优先，加载失败自动回退 CPU）。",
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

                        full { SectionTitle(if (needsInit) "首帧图片（必须）" else "首帧图片（可选）") }
                        full {
                            SettingsGroup {
                                Column(Modifier.fillMaxWidth().padding(IrisDimens.rowPadding)) {
                                    if (s.initImagePath != null) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(s.initImageName, style = IrisType.caption, color = Iris.colors.text, modifier = Modifier.weight(1f))
                                            IrisButton("更换", {
                                                pickInit.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                            }, style = IrisButtonStyle.Text, compact = true)
                                            IrisButton("清除", vm::clearInitImage, style = IrisButtonStyle.Text, compact = true)
                                        }
                                    } else {
                                        IrisButton(
                                            if (needsInit) "选择首帧图片" else "选择首帧图片（可选）",
                                            { pickInit.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                                            style = IrisButtonStyle.Tonal, compact = true,
                                        )
                                    }
                                    Spacer(Modifier.height(IrisDimens.space6))
                                    Text(
                                        if (needsInit) "Wan 2.2 14B 是图生视频：以这张图作为第一帧，按提示词生成后续动作；不选无法开始生成。"
                                        else if (m.id == VideoCatalog.MINIMAX_H3_FAST.id) "不选就是纯文生视频；选了会以这张图作为第一帧（H3 I2VA，系统自动缩放到当前分辨率）。"
                                        else "不选就是纯文生视频；选了会以这张图作为第一帧（需要和分辨率一致，系统会自动缩放裁剪）。",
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
                                    Pill("补负面词", selected = s.negative.isNotBlank(), onClick = vm::addNegative)
                                }
                                Column(Modifier.fillMaxWidth().padding(vertical = IrisDimens.space12)) {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding)) {
                                        Text("时长", style = IrisType.row, color = Iris.colors.text)
                                        Spacer(Modifier.height(IrisDimens.space6))
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6)) {
                                            if (m.id == VideoCatalog.MINIMAX_H3_FAST.id) {
                                                val opts = VideoCatalog.directFramesOptions(m.id, s.width, s.height)
                                                    .ifEmpty { VideoCatalog.H3_FRAMES.take(4) }
                                                for (f in opts) {
                                                    Pill("%.1f 秒".format(f / 24f), selected = s.frames == f) { vm.setDurationFrames(f) }
                                                }
                                            } else {
                                                for (sec in 1..maxSec) {
                                                    Pill("$sec 秒", selected = s.durationSec == sec) { vm.setDuration(sec) }
                                                }
                                            }
                                        }
                                        Spacer(Modifier.height(IrisDimens.space8))
                                        Text("分辨率", style = IrisType.row, color = Iris.colors.text)
                                        Spacer(Modifier.height(IrisDimens.space6))
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6)) {
                                            for (o in directSizes) {
                                                Pill(o.label, selected = s.width == o.w && s.height == o.h) {
                                                    vm.setSize(o.w, o.h)
                                                }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(IrisDimens.space8))
                                    Text(
                                        if (m.id == VideoCatalog.MINIMAX_H3_FAST.id)
                                            "输出：${s.width}×${s.height} · ${s.frames} 帧 · ${s.fps}fps · %.2f 秒 · 4 步蒸馏 · CFG 1.0 · 带人声/音效/音乐".format(s.frames / s.fps.coerceAtLeast(1).toFloat())
                                        else "输出：${s.width}×${s.height} · ${s.frames} 帧 · ${s.fps}fps · ${s.durationSec} 秒 · 4 步蒸馏 · CFG 1.0",
                                        style = IrisType.caption, color = Iris.colors.textSecondary,
                                        modifier = Modifier.padding(horizontal = IrisDimens.rowPadding),
                                    )
                                }
                                AdvancedFold("videogen-direct-adv") {
                                    Field(s.negative, "反向提示词（可选）", minLines = 2) { v -> vm.edit { it.copy(negative = v) } }
                                    Field(
                                        s.seed, "种子", number = true, placeholder = "留空随机", trailingText = "随机",
                                        onTrailing = if (s.seed.isBlank()) null else ({ vm.edit { it.copy(seed = "") } }),
                                    ) { v -> vm.edit { it.copy(seed = v.filter(Char::isDigit).take(18)) } }
                                    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8)) {
                                        if (m.id == VideoCatalog.MINIMAX_H3_FAST.id) {
                                            Text(
                                                "MiniMax H3 仅支持骁龙 NPU（8 Gen 3 / HTP v75+；832×480 3.0 秒档需 v79+ 的 8 Elite）：dit / vae / 音频 VAE 在 NPU，Qwen3-VL 文本编码器在 CPU；不支持 CPU 模式。",
                                                style = IrisType.caption, color = Iris.colors.textTertiary,
                                            )
                                        } else {
                                            Pill("CPU 兼容模式", selected = s.useCpu) { vm.edit { it.copy(useCpu = !it.useCpu) } }
                                            Spacer(Modifier.height(IrisDimens.space4))
                                            Text(
                                                "默认骁龙 NPU；加载失败会自动回退 CPU（很慢）。也可以在这里手动强制 CPU。",
                                                style = IrisType.caption, color = Iris.colors.textTertiary,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        full {
                            Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space12)) {
                                Text(
                                    (if (s.running) "正在生成：" else "将使用：") +
                                        "${m.name} · 本机直接生成（${if (m.id == VideoCatalog.MINIMAX_H3_FAST.id) "NPU · 带声音" else if (s.useCpu) "CPU" else "NPU 优先"}）",
                                    style = IrisType.caption, color = Iris.colors.accent,
                                    modifier = Modifier.padding(bottom = IrisDimens.space6),
                                )
                                if (!downloaded) {
                                    Text("模型还没下载完整，请先点上方模型卡片上的「下载」。", style = IrisType.caption, color = Iris.colors.warning, modifier = Modifier.padding(bottom = IrisDimens.space6))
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
    VideoCatalog.WAN22_TURBO_5B.id -> "832×480 · 1–5 秒 · 24fps · 无音频"
    VideoCatalog.MINIMAX_H3_FAST.id -> "832×480 · 0.9–3.0 秒（384×384 可 5.2 秒）· 带声音 · 可直接生成"
    VideoCatalog.NEODRAGON_V79.id -> "1024×640 · 2 秒（49 帧）· 无音频 · 仅下载"
    VideoCatalog.WAN22_14B_I2V.id -> "480×832 · 1–3 秒 · 16fps · 图生视频"
    else -> ""
}

private fun sourceLongNote(id: String): String = when (id) {
    VideoCatalog.WAN22_TURBO_5B.id -> "手机端最均衡的 5 秒视频模型（4 步蒸馏）：8 Elite 实测 832×480 5 秒约 2 分 45 秒，支持文生视频和可选首帧图生视频。"
    VideoCatalog.MINIMAX_H3_FAST.id -> "手机端少数能同时生成画面、人声、音效和音乐的模型；8 Elite 上 832×480 3.0 秒（73 帧）约 13 分钟，384×384 可到 5.2 秒（124 帧）。首帧图可选。"
    VideoCatalog.NEODRAGON_V79.id -> "速度最快，适合 2 秒动态预览和氛围镜头；8 Elite 约 25 秒一条，不支持音频。"
    VideoCatalog.WAN22_14B_I2V.id -> "画质细节最好：高低噪双模型 + 4 步蒸馏，必须给一张首帧图片；速度慢（480×832 2 秒约 9 分钟），需 12GB 级内存。"
    else -> ""
}

private fun LazyGridScope.full(key: Any? = null, content: @Composable androidx.compose.foundation.lazy.grid.LazyGridItemScope.() -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }