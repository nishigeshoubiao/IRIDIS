package com.iris.localai.ui.videogen

import android.app.Application
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.iris.localai.IrisApp
import com.iris.localai.imagegen.ImageCatalog
import com.iris.localai.imagegen.ImageDl
import com.iris.localai.imagegen.ImageDownloads
import com.iris.localai.imagegen.ImageGenEngines
import com.iris.localai.imagegen.ImageGenRepository
import com.iris.localai.imagegen.ImageModel
import com.iris.localai.imagegen.ImageRequest
import com.iris.localai.imagegen.ImageSeed
import com.iris.localai.service.ImageGenJobService
import com.iris.localai.videogen.LtxNpu
import com.iris.localai.videogen.VideoCatalog
import com.iris.localai.videogen.VideoEncoder
import com.iris.localai.videogen.VideoGenDownloads
import com.iris.localai.videogen.VideoImport
import com.iris.localai.videogen.VideoStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class VideoGenUi(
    val selectedId: String = "",
    val downloadedVideo: Set<String> = emptySet(),
    val downloadedImages: Set<String> = emptySet(),
    val downloads: Map<String, ImageDl> = emptyMap(),
    val prompt: String = "",
    val negative: String = "",
    val width: Int = 512,
    val height: Int = 512,
    /** 输出帧率；LTX 原生帧数固定时，改变帧率即可改变输出视频时长。 */
    val fps: Int = 24,
    /** 关键帧动画的输出帧数（LTX 由模型的 NPU 固定帧数决定）。 */
    val frames: Int = 72,
    val steps: Int = 8,
    val cfg: Float = 1f,
    val seed: String = "",
    val running: Boolean = false,
    val step: Int = 0,
    val total: Int = 4,
    val status: String = "",
    val resultPath: String? = null,
    val history: List<String> = emptyList(),
    val error: String? = null,
    /** 当前视频模型所在目录（公共目录或私有兜底目录）。 */
    val modelsDir: String = "",
    val migrating: Boolean = false,
    val importing: Boolean = false,
    val importProgress: Float? = null,
    val importFile: String = "",
)

class VideoGenViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as IrisApp).container
    private val repo = ImageGenRepository(app)
    private val downloader = VideoGenDownloads.get(app)
    private val engines = ImageGenEngines.get(app)

    private val _ui = MutableStateFlow(VideoGenUi(modelsDir = runCatching { VideoStorage.displayDir(app) }.getOrDefault("")))
    val ui: StateFlow<VideoGenUi> = _ui.asStateFlow()

    init {
        // 首次打开视频页：把旧目录（Android/data/<pkg>/files/videogen）里的模型自动迁移到公共目录。
        viewModelScope.launch {
            _ui.update { it.copy(migrating = true, status = "正在把已下载的视频模型移到公共目录…") }
            val result = withContext(Dispatchers.IO) {
                val moved = runCatching { VideoStorage.migrateLegacy(app) }.getOrDefault(false)
                val dir = runCatching { VideoStorage.displayDir(app) }.getOrDefault("")
                moved to dir
            }
            _ui.update {
                it.copy(
                    migrating = false,
                    modelsDir = result.second,
                    status = if (result.first) "已把已下载的视频模型移到 ${result.second}" else it.status,
                )
            }
            refresh()
        }
        viewModelScope.launch {
            downloader.states.collect { map ->
                _ui.update { it.copy(downloads = map) }
                if (map.isEmpty()) refresh()
            }
        }
    }

    fun refresh() {
        val app = getApplication<Application>()
        val v = VideoCatalog.downloadedVideo(app)
        val imgs = runCatching { repo.downloaded() }.getOrDefault(emptySet())
        val dir = runCatching { VideoStorage.displayDir(app) }.getOrDefault(_ui.value.modelsDir)
        _ui.update { s ->
            val valid = VideoCatalog.all().any { it.id == s.selectedId }
            val preferred = VideoCatalog.videoModels.firstOrNull { it.id in v }?.id
                ?: VideoCatalog.localModels.firstOrNull { it.id in imgs }?.id
                ?: VideoCatalog.videoModels.firstOrNull()?.id ?: ""
            val targetId = if (valid) s.selectedId else preferred
            val base = s.copy(downloadedVideo = v, downloadedImages = imgs, modelsDir = dir)
            if (targetId != s.selectedId) {
                VideoCatalog.all().firstOrNull { it.id == targetId }?.let { applyModelDefaults(base, it) } ?: base.copy(selectedId = targetId)
            } else base
        }
    }

    fun edit(t: (VideoGenUi) -> VideoGenUi) = _ui.update { t(it) }

    private fun applyModelDefaults(s: VideoGenUi, m: ImageModel): VideoGenUi {
        val shape = if (VideoCatalog.videoModels.any { it.id == m.id }) LtxNpu.shapeOf(m) else null
        return s.copy(
            selectedId = m.id,
            steps = if (shape != null) 8 else m.defaultSteps.coerceIn(4, 20),
            cfg = if (shape != null) 1f else m.defaultCfg,
            width = shape?.first ?: 512,
            height = shape?.second ?: 512,
            fps = if (shape != null) 24 else 12,
            frames = shape?.third ?: 72,
        )
    }

    fun select(m: ImageModel) = _ui.update { applyModelDefaults(it, m) }

    fun downloadVideo(m: ImageModel) {
        val app = getApplication<Application>()
        val failed = downloader.states.value[m.id] is ImageDl.Failed
        downloader.clearError(m.id)
        viewModelScope.launch {
            val root = withContext(Dispatchers.IO) {
                VideoStorage.downloadRoot(app, m).apply { mkdirs() }
            }
            val src = container.settings.current.downloadSource
            if (failed) downloader.retryOtherSource(m, root, src) { refresh() }
            else downloader.start(m, root, src) { refresh() }
        }
    }

    fun cancelDownload(m: ImageModel) { downloader.cancel(m.id); refresh() }

    fun deleteVideo(m: ImageModel) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                // 保留被另一套视频模型或生图模型共用的 _shared 文件（T5/VAE/stub）
                ImageDownloads.delete(VideoStorage.roots(app), m, VideoCatalog.all() + ImageCatalog.known)
            }
            refresh()
        }
    }

    /** 导入本地 LTX-Video 模型文件夹（系统文件夹选择器返回的 tree Uri）。 */
    fun importVideoTree(uri: Uri) {
        if (_ui.value.importing) return
        val app = getApplication<Application>()
        _ui.update { it.copy(importing = true, importProgress = 0f, importFile = "扫描文件夹…", error = null, status = "") }
        container.scope.launch(Dispatchers.IO) {
            val r = VideoImport.importTree(app, uri) { frac, name ->
                _ui.update { it.copy(importProgress = frac, importFile = name) }
            }
            r.onSuccess { msg ->
                _ui.update { it.copy(importing = false, importProgress = null, importFile = "", status = msg) }
                refresh()
            }.onFailure { e ->
                _ui.update { it.copy(importing = false, importProgress = null, importFile = "", error = e.message ?: "导入失败") }
            }
        }
    }

    /** 真正用于出画面的本地模型：本地卡片选中则用它，否则用第一个已下载的本地生图模型。 */
    fun engineModel(s: VideoGenUi = _ui.value): ImageModel? {
        val locals = VideoCatalog.localModels
        return locals.firstOrNull { it.id == s.selectedId && it.id in s.downloadedImages }
            ?: locals.firstOrNull { it.id in s.downloadedImages }
    }

    fun selectedModel(s: VideoGenUi = _ui.value): ImageModel? = VideoCatalog.all().firstOrNull { it.id == s.selectedId }

    fun ltxShape(s: VideoGenUi = _ui.value): Triple<Int, Int, Int>? = selectedModel(s)?.let { LtxNpu.shapeOf(it) }

    /** 当前选中的是已下载、且本机可运行的 LTX-Video QNN 模型？ */
    fun ltxReady(s: VideoGenUi = _ui.value): Boolean {
        val sel = selectedModel(s) ?: return false
        if (sel.id !in VideoCatalog.videoModels.map { it.id }) return false
        return sel.id in s.downloadedVideo && LtxNpu.runtimeProblem(getApplication()) == null
    }

    fun canGenerate(s: VideoGenUi = _ui.value): Boolean =
        !s.running && !s.importing && s.prompt.isNotBlank() && (ltxReady(s) || engineModel(s) != null)

    fun addQuality() {
        edit { s ->
            val q = "，电影感构图，细节丰富，光影层次分明，高画质"
            if (s.prompt.contains("电影感构图")) s else s.copy(prompt = s.prompt.trimEnd() + q)
        }
    }

    fun addNegative() {
        edit { s ->
            if (s.negative.isNotBlank()) s else s.copy(negative = "模糊，低质量，变形，水印，闪烁，文字")
        }
    }

    fun generate() {
        val app = getApplication<Application>()
        val s = _ui.value
        val sel = selectedModel(s)
        val isVideo = sel != null && sel.id in VideoCatalog.videoModels.map { it.id }
        if (sel == null) { _ui.update { it.copy(error = "请先选择模型") }; return }
        if (isVideo && sel.id !in s.downloadedVideo) {
            _ui.update { it.copy(error = "请先点模型卡片上的「下载」，把 LTX 模型和配套 T5/VAE 下载完整，或导入已有视频模型") }
            return
        }
        if (isVideo) {
            LtxNpu.runtimeProblem(app)?.let { msg -> _ui.update { it.copy(error = msg) }; return }
        }
        val model = engineModel(s)
        if (!isVideo && model == null) { _ui.update { it.copy(error = "请先在生图页下载本地模型（推荐 Z-Image Turbo（NPU）或 SD1.5（NPU））") }; return }
        if (s.prompt.isBlank()) { _ui.update { it.copy(error = "请先输入提示词") }; return }
        if (s.running) return
        val steps = if (isVideo) s.steps.coerceIn(4, 8) else s.steps.coerceIn(4, 20)
        val seed = ImageSeed.fromField(s.seed).takeIf { it >= 0 }
        val keyFps = s.fps.coerceIn(8, 30)
        val keyFrames = if (isVideo) (ltxShape(s)?.third ?: s.frames).coerceIn(8, 600) else s.frames.coerceIn(8, 600)
        val keyDuration = keyFrames.toFloat() / keyFps
        val outW = s.width.coerceAtLeast(64).let { it - (it % 2) }
        val outH = s.height.coerceAtLeast(64).let { it - (it % 2) }
        val req0 = if (isVideo) null else ImageRequest(
            prompt = s.prompt.trim(), negative = s.negative.trim(),
            width = s.width, height = s.height, steps = steps, cfg = s.cfg, seed = ImageSeed.fromField(s.seed),
        ).normalize(model!!)

        _ui.update {
            it.copy(
                running = true, error = null, resultPath = null, step = 0,
                total = if (isVideo) steps else 4,
                status = "正在关闭文字模型，释放内存…",
            )
        }
        viewModelScope.launch {
            // 与生图一致：加载本地大模型前先卸载正在占内存的语言/文字模型（下次对话会自动重新加载）。
            if (container.engine.busy.value != null) {
                _ui.update { it.copy(running = false, status = "", error = "文字模型正在回复，请稍后再生成视频") }
                return@launch
            }
            runCatching { container.engine.unload("为视频生成让出内存") }
            ImageGenJobService.start(app)
            if (isVideo) {
                _ui.update { it.copy(status = "准备加载 LTX-Video NPU…") }
                val r = LtxNpu.generate(
                    context = app, model = sel, prompt = s.prompt, negative = s.negative,
                    steps = steps, cfg = s.cfg, seed = seed,
                    outWidth = outW, outHeight = outH, outFps = keyFps,
                    onStage = { msg -> _ui.update { it.copy(status = msg) } },
                    onProgress = { step, total -> _ui.update { it.copy(step = step, total = total) } },
                )
                r.onSuccess { f ->
                    _ui.update { u ->
                        val h = (listOf(f.absolutePath) + u.history.filter { it != f.absolutePath }).take(12)
                        u.copy(running = false, resultPath = f.absolutePath, history = h, status = "LTX-Video NPU 已生成：${f.name}（${outW}×${outH} · ${keyFps}fps · ${maxOf(1, f.length() / 1024)} KB）")
                    }
                }.onFailure { e ->
                    _ui.update { it.copy(running = false, error = e.message ?: e.javaClass.simpleName, status = "") }
                }
                return@launch
            }
            _ui.update { it.copy(status = "准备生成关键帧…") }
            val r = withContext(Dispatchers.Default) {
                runCatching {
                    val cues = listOf("，电影感广角构图，主体清晰，细节丰富", "，镜头缓慢推进，主体自然运动，电影感光影")
                    val bitmaps = ArrayList<android.graphics.Bitmap>()
                    cues.forEachIndexed { k, cue ->
                        _ui.update { it.copy(step = k * 2, total = 4, status = "生成关键帧 ${k + 1}/${cues.size}…") }
                        val req = req0!!.copy(prompt = req0.prompt + cue, seed = req0.seed + k)
                        val png = engines.generate(req, model!!) { step, total ->
                            _ui.update { it.copy(step = k * 2 + step.toFloat().div(total.coerceAtLeast(1)).times(2).toInt(), total = 4, status = "生成关键帧 ${k + 1}/${cues.size} · $step/$total") }
                        }.getOrThrow()
                        val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: error("关键帧解码失败")
                        bitmaps.add(bmp)
                    }
                    _ui.update { it.copy(status = "正在运镜并编码 MP4（${outW}×${outH} · ${keyFps}fps · ${keyFrames} 帧 · %.1f 秒）…".format(keyDuration), step = 4, total = 4) }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val out = File(app.cacheDir, "shared/VID_${stamp}.mp4").apply { parentFile?.mkdirs() }
                    val file = VideoEncoder.encode(bitmaps, out, outW, outH, fps = keyFps, totalFrames = keyFrames).getOrThrow()
                    bitmaps.forEach { runCatching { it.recycle() } }
                    file
                }
            }
            r.onSuccess { f ->
                _ui.update { u ->
                    val h = (listOf(f.absolutePath) + u.history.filter { it != f.absolutePath }).take(12)
                    u.copy(running = false, resultPath = f.absolutePath, history = h, status = "已生成：${f.name}（${outW}×${outH} · ${keyFps}fps · ${keyFrames} 帧 · %.1f 秒 · ${maxOf(1, f.length() / 1024)} KB）".format(keyDuration))
                }
            }.onFailure { e ->
                _ui.update { it.copy(running = false, error = e.message ?: e.javaClass.simpleName, status = "") }
            }
        }
    }

    /** 3.7.18：删除生成结果文件，并从当前结果与历史记录中移除。 */
    fun deleteResult(path: String) {
        if (path.isBlank()) return
        val file = File(path)
        val removed = runCatching { file.isFile && file.delete() }.getOrDefault(false)
        _ui.update { u ->
            val wasResult = u.resultPath == path
            u.copy(
                history = u.history.filter { it != path },
                resultPath = if (wasResult) null else u.resultPath,
                status = if (wasResult) (if (removed) "已删除视频：${file.name}" else "已从列表移除：${file.name}") else u.status,
            )
        }
    }

    fun cancel() {
        runCatching { LtxNpu.cancel() }
        runCatching { engines.cancel() }
        _ui.update { it.copy(running = false, status = "已停止") }
    }
}
