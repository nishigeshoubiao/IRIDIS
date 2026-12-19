package com.iris.localai.ui.videogen

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.foundation.layout.width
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
import com.iris.localai.imagegen.ImageGenFiles
import com.iris.localai.ui.components.AdvancedFold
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
import com.iris.localai.ui.imagegen.ImportChip
import com.iris.localai.ui.imagegen.ModelChip
import com.iris.localai.ui.imagegen.Pill
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisType
import com.iris.localai.videogen.VideoCatalog
import com.iris.localai.videogen.LtxNpu
import java.io.File
import kotlin.math.roundToInt

private data class VideoSize(val label: String, val w: Int, val h: Int)

/** 3.7.15 AI 视频页：与生图页同一套布局/模型卡片/下载按钮，软件内直接下载 NPU 视频模型。 */
@Composable
fun VideoGenScreen(onBack: () -> Unit, onOpenImageGen: () -> Unit, vm: VideoGenViewModel = viewModel()) {
    val s by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val localIds = remember { VideoCatalog.localModels.map { it.id }.toSet() }
    val videoIds = remember { VideoCatalog.videoModels.map { it.id }.toSet() }
    val engine = vm.engineModel(s)
    val selected = vm.selectedModel(s)
    val ltxShape = selected?.let { LtxNpu.shapeOf(it) }
    val sizeOptions = remember(ltxShape) {
        when {
            ltxShape != null -> {
                fun even(v: Int) = ((v / 2) * 2).coerceAtLeast(64)
                val nw = ltxShape.first
                val nh = ltxShape.second
                val smallW = even((nw * 0.75f).roundToInt())
                val smallH = even((nh * 0.75f).roundToInt())
                val up = if (nw * 1.5f <= 1024f) 1.5f else 1.25f
                val upW = even((nw * up).roundToInt())
                val upH = even((nh * up).roundToInt())
                listOf(
                    VideoSize("原生 $nw×$nh", nw, nh),
                    VideoSize("$smallW×$smallH", smallW, smallH),
                    VideoSize("$upW×$upH", upW, upH),
                ).distinctBy { it.w to it.h }
            }
            else -> listOf(
                VideoSize("1:1 · 512×512", 512, 512), VideoSize("3:2 · 768×512", 768, 512),
                VideoSize("16:10 · 512×320", 512, 320), VideoSize("1:1 · 768×768", 768, 768),
            )
        }
    }

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.importVideoTree(uri)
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

    Box(Modifier.fillMaxSize()) {
        SubpageScaffold("AI 视频", onBack, scrollUnder = false) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(104.dp),
                modifier = Modifier.fillMaxSize().imePadding().navigationBarsPadding(),
                contentPadding = PaddingValues(bottom = IrisDimens.space32),
                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space6),
                verticalArrangement = Arrangement.spacedBy(IrisDimens.space6),
            ) {
                full { SectionTitle("模型") }
                if (s.downloadedVideo.isEmpty()) full { GroupFootnote("点模型卡片上的「下载」可在软件内直接下载完整 LTX-Video NPU 模型（已合并配套 T5 文本编码器与 VAE）；也可以选本地生图模型（Z-Image Turbo / SD1.5 NPU）做关键帧动画。") }
                full {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = IrisDimens.groupGutter)
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
                    ) {
                        for (m0 in VideoCatalog.all()) {
                            val isVideo = m0.id in videoIds
                            val m = if (isVideo) m0 else m0.copy(note = "在生图页下载 · " + m0.note)
                            val downloaded = if (isVideo) m0.id in s.downloadedVideo else m0.id in s.downloadedImages
                            ModelChip(
                                m = m, selected = m0.id == s.selectedId, downloaded = downloaded,
                                dl = s.downloads[m0.id],
                                onClick = { vm.select(m0) },
                                onDownload = { if (isVideo) vm.downloadVideo(m0) else onOpenImageGen() },
                                onCancel = { vm.cancelDownload(m0) },
                                onDelete = { if (isVideo) vm.deleteVideo(m0) },
                                canDelete = isVideo,
                            )
                        }
                        ImportChip(
                            progress = if (s.importing) (s.importProgress ?: 0f) else null,
                            file = s.importFile,
                            title = "导入视频模型",
                            note = "选择含 LTX chunk/VAE/T5 的文件夹",
                            onClick = { treePicker.launch(null) },
                        )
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
                                    for (o in sizeOptions) {
                                        Pill(o.label, selected = s.width == o.w && s.height == o.h) {
                                            vm.edit { it.copy(width = o.w, height = o.h) }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(IrisDimens.space6))
                            if (ltxShape != null) {
                                val nativeFrames = ltxShape.third
                                val sec = nativeFrames.toFloat() / s.fps.coerceAtLeast(1)
                                val minSec = (nativeFrames / 30f).coerceAtLeast(1f)
                                val maxSec = (nativeFrames / 8f).coerceAtMost(15f)
                                SliderRow("时长", sec.coerceIn(minSec, maxSec), minSec..maxSec, "%.1f 秒".format(sec), steps = 12) { v ->
                                    val fps = (nativeFrames / v.coerceIn(minSec, maxSec)).roundToInt().coerceIn(8, 30)
                                    vm.edit { it.copy(fps = fps) }
                                }
                                Text(
                                    "输出帧率 ${s.fps}fps · LTX NPU 原生固定 $nativeFrames 帧（通过帧率调节时长）\n输出尺寸 ${s.width}×${s.height}（采样 ${ltxShape.first}×${ltxShape.second}）",
                                    style = IrisType.caption, color = Iris.colors.textSecondary,
                                    modifier = Modifier.padding(horizontal = IrisDimens.rowPadding),
                                )
                            } else {
                                SliderRow("帧率", s.fps.toFloat(), 8f..30f, "${s.fps}fps", steps = 21) { v ->
                                    vm.edit { it.copy(fps = v.roundToInt().coerceIn(8, 30)) }
                                }
                                SliderRow("帧数", s.frames.toFloat(), 16f..360f, "${s.frames} 帧", steps = 86) { v ->
                                    vm.edit { it.copy(frames = ((v.roundToInt() / 4) * 4).coerceIn(8, 600)) }
                                }
                                Text(
                                    "输出：${s.width}×${s.height} · ${s.frames} 帧 · %.1f 秒 · ${s.fps}fps（拖动帧数/帧率可改时长与帧数）".format(s.frames.toFloat() / s.fps.coerceAtLeast(1)),
                                    style = IrisType.caption, color = Iris.colors.textSecondary,
                                    modifier = Modifier.padding(horizontal = IrisDimens.rowPadding),
                                )
                            }
                        }
                        AdvancedFold("videogen-adv") {
                            Field(s.negative, "反向提示词", minLines = 2) { v -> vm.edit { it.copy(negative = v) } }
                            SliderRow("步数", s.steps.toFloat(), if (ltxShape != null) 4f..8f else 4f..20f, s.steps.toString(), steps = if (ltxShape != null) 4 else 16) { v ->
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
                                if (ltxShape != null) "输出：${s.width}×${s.height} · ${s.fps}fps · %.1f 秒（LTX 原生 ${ltxShape.first}×${ltxShape.second} · ${ltxShape.third} 帧）".format(ltxShape.third.toFloat() / s.fps.coerceAtLeast(1))
                                else "输出：${s.width}×${s.height} · ${s.frames} 帧 · %.1f 秒 · ${s.fps}fps（2 张关键帧自动运镜）".format(s.frames.toFloat() / s.fps.coerceAtLeast(1)),
                                style = IrisType.caption, color = Iris.colors.textSecondary,
                                modifier = Modifier.padding(horizontal = IrisDimens.rowPadding, vertical = IrisDimens.space8),
                            )
                        }
                    }
                }

                full {
                    Column(Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space12)) {
                        val selectedLtx = selected != null && selected.id in videoIds
                        val ltxOk = selected != null && vm.ltxReady(s)
                        val engineName = if (selectedLtx) selected!!.name else (engine?.name ?: "未下载本地生图模型")
                        val extra = when {
                            selectedLtx && ltxOk -> " · Hexagon HTP v81 NPU 原生推理（T5 CPU + 4 chunk NPU）"
                            selectedLtx && selected!!.id !in s.downloadedVideo -> " · 未下载（点上方模型卡片下载，已含 T5/VAE 配套）"
                            selectedLtx -> " · " + (LtxNpu.runtimeProblem(context) ?: "运行时不可用")
                            selected != null && selected.id in localIds && selected.id in s.downloadedImages -> " · 本地 NPU/关键帧动画"
                            else -> " · 本地关键帧动画"
                        }
                        Text(
                            (if (s.running) "正在生成：" else "将使用：") + engineName + extra,
                            style = IrisType.caption, color = Iris.colors.accent,
                            modifier = Modifier.padding(bottom = IrisDimens.space6),
                        )
                        if (selectedLtx && selected!!.id !in s.downloadedVideo) {
                            Text("请先点顶部 LTX 模型卡片上的「下载」（约 9.6GB / 8.6GB，含 T5 与 VAE，支持断点续传与换源）。", style = IrisType.caption, color = Iris.colors.textSecondary, modifier = Modifier.padding(bottom = IrisDimens.space6))
                        }
                        if (!selectedLtx && engine == null) {
                            Text("请先到生图页下载 Z-Image Turbo（NPU）或 SD1.5（NPU），或选一个已下载的 LTX-Video NPU 模型。", style = IrisType.caption, color = Iris.colors.textSecondary, modifier = Modifier.padding(bottom = IrisDimens.space6))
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

private fun LazyGridScope.full(key: Any? = null, content: @Composable androidx.compose.foundation.lazy.grid.LazyGridItemScope.() -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }
