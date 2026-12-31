package com.iris.localai.ui.videogen

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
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
import com.iris.localai.service.VideoJobService
import com.iris.localai.videogen.RemoteVideoGen
import com.iris.localai.videogen.VideoCatalog
import com.iris.localai.videogen.H3PiVideoEngine
import com.iris.localai.videogen.VideoEncoder
import com.iris.localai.videogen.VideoGenDownloads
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
    /** 已下载完整的 Nightmare 模型源。 */
    val downloadedVideo: Set<String> = emptySet(),
    val downloadedImages: Set<String> = emptySet(),
    val downloads: Map<String, ImageDl> = emptyMap(),
    val prompt: String = "",
    val negative: String = "",
    val width: Int = 512,
    val height: Int = 512,
    val fps: Int = 12,
    /** 输出帧数；直接生成模型由 时长×fps+1 计算。 */
    val frames: Int = 72,
    /** 3.7.120：Wan 直接生成的时长（秒）。 */
    val durationSec: Int = 5,
    val steps: Int = 16,
    val cfg: Float = 7f,
    val seed: String = "",
    /** 3.7.120：Wan 14B I2V 首帧 / Wan 5B 可选首帧（已复制到应用缓存的原图路径）。 */
    val initImagePath: String? = null,
    val initImageName: String = "",
    /** 3.7.120：高级选项：CPU 兼容模式（NPU 不可用时手动切换）。 */
    val useCpu: Boolean = false,
    val running: Boolean = false,
    val step: Int = 0,
    val total: Int = 4,
    /** 3.7.208：直出视频的平滑进度 0..1（原生无逐步回调，按耗时估算）。 */
    val progress: Float = 0f,
    /** 3.7.208：本次生成开始时间，用于显示已运行时间。 */
    val startedAt: Long = 0L,
    val status: String = "",
    val resultPath: String? = null,
    val history: List<String> = emptyList(),
    val error: String? = null,
    /** 当前视频模型所在目录（公共目录或私有兜底目录）。 */
    val modelsDir: String = "",
    val migrating: Boolean = false,
    val licenseAsk: String? = null,
)

class VideoGenViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as IrisApp).container
    private val repo = ImageGenRepository(app)
    private val downloader = VideoGenDownloads.get(app)
    private val engines = ImageGenEngines.get(app)
    private val prefs = app.getSharedPreferences("iris_imagegen", Context.MODE_PRIVATE)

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

    /** 3.7.208：视频历史不再只存在内存里——同时扫描聊天生成的 workspace/videos 与本页缓存中的 VID_*.mp4。 */
    private fun diskHistory(app: Application, current: List<String> = emptyList()): List<String> {
        val wsRoot = runCatching { (app as? IrisApp)?.container?.agent?.workspace?.value?.root }.getOrNull()
            ?: File(app.filesDir, "workspace")
        val dirs = listOf(File(wsRoot, "videos"), File(app.cacheDir, "shared"))
        val found = dirs.flatMap { d ->
            d.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("VID_") && it.name.endsWith(".mp4") }.map { it.absolutePath }
        }
        return (found + current).distinct().filter { File(it).isFile }
            .sortedByDescending { File(it).lastModified() }.take(24)
    }

    fun refresh() {
        val app = getApplication<Application>()
        val v = VideoCatalog.downloadedVideo(app)
        val imgs = runCatching { repo.downloaded() }.getOrDefault(emptySet())
        val dir = runCatching { VideoStorage.displayDir(app) }.getOrDefault(_ui.value.modelsDir)
        val hist = diskHistory(app, _ui.value.history)
        _ui.update { s ->
            val valid = VideoCatalog.all().any { it.id == s.selectedId }
            // 优先选已下载的直接生成视频模型，其次已下载的本地生图模型，再其次 Nightmare 源。
            val preferred = VideoCatalog.sourceModels.firstOrNull { VideoCatalog.canRunInApp(it.id) && it.id in v }?.id
                ?: VideoCatalog.localModels.firstOrNull { it.id in imgs }?.id
                ?: VideoCatalog.sourceModels.firstOrNull { it.id in v }?.id
                ?: VideoCatalog.sourceModels.firstOrNull()?.id
                ?: ""
            val targetId = if (valid) s.selectedId else preferred
            val base = s.copy(downloadedVideo = v, downloadedImages = imgs, modelsDir = dir, history = hist)
            if (targetId != s.selectedId) {
                VideoCatalog.all().firstOrNull { it.id == targetId }?.let { applyModelDefaults(base, it) } ?: base.copy(selectedId = targetId)
            } else base
        }
    }

    fun edit(t: (VideoGenUi) -> VideoGenUi) = _ui.update { t(it) }

    private fun applyModelDefaults(s: VideoGenUi, m: ImageModel): VideoGenUi {
        val direct = VideoCatalog.canRunInApp(m.id)
        val src = VideoCatalog.sourceSpec(m.id)
        val fps = if (direct) VideoCatalog.directFps(m.id) else 12
        val w = src?.first ?: 512
        val h = src?.second ?: 512
        val frames = VideoCatalog.defaultFrames(m.id, w, h)
        return s.copy(
            selectedId = m.id,
            steps = if (direct) (if (m.id == VideoCatalog.MINIMAX_H3_PI15.id) 2 else 4) else m.defaultSteps.coerceIn(4, 20),
            cfg = if (direct) 1f else m.defaultCfg,
            width = w,
            height = h,
            fps = fps,
            frames = frames,
            durationSec = if (direct) ((frames - 1) / fps).coerceAtLeast(1) else 0,
            initImagePath = if (direct) s.initImagePath else null,
            initImageName = if (direct) s.initImageName else "",
            useCpu = if (direct) s.useCpu else false,
        )
    }

    fun select(m: ImageModel) = _ui.update {
        applyModelDefaults(it.copy(error = null, status = ""), m)
    }

    fun downloadVideo(m: ImageModel) {
        // 非商用 / 地区限制许可的模型（MiniMax H3），首次下载前先确认
        if (m.licenseUrl.isNotEmpty() && !prefs.getBoolean("license:" + m.id, false)) {
            _ui.update { it.copy(licenseAsk = m.id) }
            return
        }
        startDownloadVideo(m)
    }

    private fun startDownloadVideo(m: ImageModel) {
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

    /** 许可确认（同意后开始下载，之后不再问）。 */
    fun acceptLicense(accept: Boolean) {
        val id = _ui.value.licenseAsk ?: return
        _ui.update { it.copy(licenseAsk = null) }
        if (!accept) return
        prefs.edit().putBoolean("license:$id", true).apply()
        VideoCatalog.all().firstOrNull { it.id == id }?.let(::downloadVideo)
    }

    fun cancelDownload(m: ImageModel) { downloader.cancel(m.id); refresh() }

    fun deleteVideo(m: ImageModel) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                // 保留被另一套模型或生图模型共用的 _shared 文件（umt5 / TAEHV）
                ImageDownloads.delete(VideoStorage.roots(app), m, VideoCatalog.all() + ImageCatalog.known)
            }
            refresh()
        }
    }

    /** 3.7.120：选择 Wan 首帧图片，解码并缩小到 <=1280px 存成 PNG 缓存在应用内（服务进程按目标尺寸再缩放）。 */
    fun pickInitImage(uri: Uri) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bmp = app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                        ?: error("无法读取所选图片")
                    val maxSide = maxOf(bmp.width, bmp.height)
                    val scaled = if (maxSide > 1280) {
                        val k = 1280f / maxSide
                        Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(32), (bmp.height * k).toInt().coerceAtLeast(32), true)
                            .also { if (it !== bmp) bmp.recycle() }
                    } else bmp
                    val dir = File(app.cacheDir, "video-init").apply { mkdirs() }
                    val out = File(dir, "init_${System.currentTimeMillis()}.png")
                    out.outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    scaled.recycle()
                    out.absolutePath
                }
            }
            result.onSuccess { path ->
                // 清掉旧缓存
                _ui.value.initImagePath?.let { old -> if (old != path) runCatching { File(old).delete() } }
                _ui.update { it.copy(initImagePath = path, initImageName = File(path).name, error = null) }
            }.onFailure { e ->
                _ui.update { it.copy(error = "首帧图片读取失败：" + (e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    fun clearInitImage() {
        _ui.value.initImagePath?.let { runCatching { File(it).delete() } }
        _ui.update { it.copy(initImagePath = null, initImageName = "") }
    }

    /** 真正用于出画面的本地生图模型：直接生成模型 / Nightmare 仅下载模型都返回 null。 */
    fun engineModel(s: VideoGenUi = _ui.value): ImageModel? {
        val sel = selectedModel(s)
        if (sel == null || VideoCatalog.isSourceOnly(sel.id)) return null
        val locals = VideoCatalog.localModels
        return locals.firstOrNull { it.id == s.selectedId && it.id in s.downloadedImages }
            ?: locals.firstOrNull { it.id in s.downloadedImages }
    }

    fun selectedModel(s: VideoGenUi = _ui.value): ImageModel? = VideoCatalog.all().firstOrNull { it.id == s.selectedId }

    /** 3.7.208：pi-H3 1.5 固定 512×288（16:9）· 24fps，时长可选官方 107 帧（4.5 秒）或 158 帧（6.6 秒）。 */
    fun setDuration(sec: Int) {
        val s = _ui.value
        if (!VideoCatalog.canRunInApp(s.selectedId)) return
        setDurationFrames(if (sec <= 5) 107 else 158)
    }

    fun setDurationFrames(frames: Int) {
        val s = _ui.value
        if (s.selectedId != VideoCatalog.MINIMAX_H3_PI15.id) return
        val f = VideoCatalog.fitH3Frames(s.width, s.height, frames)
        _ui.update { it.copy(frames = f, fps = 24, durationSec = ((f - 1) / 24f).toInt().coerceAtLeast(1)) }
    }

    fun setSize(w: Int, h: Int) {
        _ui.update { s ->
            if (s.selectedId == VideoCatalog.MINIMAX_H3_PI15.id) {
                s.copy(width = w, height = h, fps = 24)
            } else s.copy(width = w, height = h)
        }
    }

    fun canGenerate(s: VideoGenUi = _ui.value): Boolean {
        val sel = selectedModel(s) ?: return false
        if (s.running) return false
        if (VideoCatalog.canRunInApp(sel.id)) {
            return sel.id in s.downloadedVideo && s.prompt.isNotBlank() &&
                (!VideoCatalog.needsInitImage(sel.id) || s.initImagePath != null)
        }
        return !VideoCatalog.isSourceOnly(sel.id) && s.prompt.isNotBlank() && engineModel(s) != null
    }

    fun addQuality() {
        edit { s ->
            val q = "，电影感构图，细节丰富，光影层次分明，高画质"
            if (s.prompt.contains("电影感构图")) s else s.copy(prompt = s.prompt.trimEnd() + q)
        }
    }

    /** 3.7.208：补镜头/稳定性描述，对 2 步蒸馏视频模型比堆负面词更有效。 */
    fun addCamera() {
        edit { s ->
            val q = "，镜头缓慢推近，主体动作连贯自然，画面稳定无闪烁，光影层次丰富"
            if (s.prompt.contains("镜头缓慢推近")) s else s.copy(prompt = s.prompt.trimEnd() + q)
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
        if (sel == null) { _ui.update { it.copy(error = "请先选择模型") }; return }
        if (VideoCatalog.canRunInApp(sel.id)) {
            generateDirect(app, sel, s)
            return
        }
        if (VideoCatalog.isSourceOnly(sel.id)) {
            _ui.update {
                it.copy(
                    error = "「${sel.name}」当前无法直接生成：请在「AI 视频」选择并下载 MiniMax-H3 pi-H3 1.5 Q4（带声音，MobiInfer 官方视频管线）。"
                )
            }
            return
        }
        val model = engineModel(s)
        if (model == null) { _ui.update { it.copy(error = "请先在生图页下载本地模型（推荐 Z-Image Turbo（NPU）或 SD1.5（NPU））") }; return }
        if (s.prompt.isBlank()) { _ui.update { it.copy(error = "请先输入提示词") }; return }
        if (s.running) return
        val steps = s.steps.coerceIn(4, 20)
        val keyFps = s.fps.coerceIn(8, 30)
        val keyFrames = s.frames.coerceIn(8, 600)
        val keyDuration = keyFrames.toFloat() / keyFps
        val outW = s.width.coerceAtLeast(64).let { it - (it % 2) }
        val outH = s.height.coerceAtLeast(64).let { it - (it % 2) }
        val req0 = ImageRequest(
            prompt = s.prompt.trim(), negative = s.negative.trim(),
            width = s.width, height = s.height, steps = steps, cfg = s.cfg, seed = ImageSeed.fromField(s.seed),
        ).normalize(model)

        _ui.update {
            it.copy(
                running = true, error = null, resultPath = null, step = 0, total = 4,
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
            _ui.update { it.copy(status = "准备生成关键帧…") }
            val r = withContext(Dispatchers.Default) {
                runCatching {
                    val cues = listOf("，电影感广角构图，主体清晰，细节丰富", "，镜头缓慢推进，主体自然运动，电影感光影")
                    val bitmaps = ArrayList<Bitmap>()
                    cues.forEachIndexed { k, cue ->
                        _ui.update { it.copy(step = k * 2, total = 4, status = "生成关键帧 ${k + 1}/${cues.size}…") }
                        val req = req0.copy(prompt = req0.prompt + cue, seed = req0.seed + k)
                        val png = engines.generate(req, model) { step, total ->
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
                _ui.update { it.copy(running = false, progress = 0f, error = e.message ?: e.javaClass.simpleName, status = "") }
            }
        }
    }

    /** 3.7.205：直接生成（:imagegen 进程；MobiInfer libimagegen.so + libstable-diffusion.so 的 pi-H3 视频管线）。 */
    private fun generateDirect(app: Application, sel: ImageModel, s: VideoGenUi) {
        if (sel.id !in s.downloadedVideo) {
            _ui.update { it.copy(error = "「${sel.name}」还没下载完整，请先点模型卡片的「下载」") }
            return
        }
        if (s.prompt.isBlank()) { _ui.update { it.copy(error = "请先输入提示词") }; return }
        if (s.running) return
        val isH3 = sel.id == VideoCatalog.MINIMAX_H3_PI15.id
        if (isH3) {
            H3PiVideoEngine.memoryBlockReason(app, sel.id)?.let { msg ->
                _ui.update { it.copy(error = msg) }
                return
            }
        }
        if (isH3 && s.useCpu) {
            _ui.update { it.copy(error = "MiniMax-H3 pi-H3 1.5 只支持骁龙 Hexagon NPU（HTP v79+），不支持 CPU 兼容模式") }
            return
        }

        val fps = VideoCatalog.directFps(sel.id)
        val width = s.width.coerceIn(256, 512).let { it - (it % 32) }
        val height = s.height.coerceIn(288, 288).let { it - (it % 32) }
        val frames = if (isH3) VideoCatalog.fitH3Frames(width, height, s.frames) else s.frames.coerceIn(8, 600)
        val seed = ImageSeed.fromField(s.seed)
        val sampler = "euler"
        val initPath = s.initImagePath
        val useCpu = if (isH3) false else s.useCpu
        val args = Bundle().apply {
            putString("model", sel.id)
            putString("prompt", s.prompt.trim())
            putString("negative", s.negative.trim())
            putInt("width", width); putInt("height", height)
            putInt("frames", frames); putInt("fps", fps)
            putLong("seed", seed)
            putString("sampler", sampler)
            putString("init", initPath ?: "")
            putBoolean("useCpu", useCpu)
        }

        _ui.update {
            it.copy(
                running = true, error = null, resultPath = null, step = 0, total = if (isH3) 100 else 4,
                progress = 0f, startedAt = System.currentTimeMillis(),
                status = if (isH3) "正在关闭文字模型、释放内存并准备 MobiInfer pi-H3 NPU…" else "正在关闭文字模型并释放内存…",
            )
        }
        viewModelScope.launch {
            if (container.engine.busy.value != null) {
                _ui.update { it.copy(running = false, status = "", error = "文字模型正在回复，请稍后再生成视频") }
                return@launch
            }
            runCatching { container.engine.unload("为视频生成让出内存") }
            // 视频和生图共用 :imagegen 进程，先让 MOSS-Image 释放 NPU 内存再加载 MobiInfer pi-H3。
            runCatching { engines.releaseBlocking() }
            VideoJobService.start(app)
            _ui.update { it.copy(status = "正在启动视频引擎…") }
            val r = RemoteVideoGen.get(app).generate(
                args,
                onProgress = { step, total ->
                    if (isH3 && total == 100) {
                        _ui.update { it.copy(step = step, total = 100, progress = (step / 100f).coerceIn(0f, 1f)) }
                    } else if (total > 0) {
                        _ui.update { it.copy(step = step, total = total, status = "采样 $step/$total") }
                    } else {
                        _ui.update { it.copy(status = if (step > 0) "模型加载 / 采样准备（$step）…" else "加载模型 / 解码…") }
                    }
                },
                onStatus = { text -> _ui.update { it.copy(status = text) } },
            )
            VideoJobService.stop(app)
            r.onSuccess { f ->
                _ui.update { u ->
                    val h = diskHistory(app, listOf(f.absolutePath) + u.history.filter { it != f.absolutePath }).take(24)
                    u.copy(
                        running = false, resultPath = f.absolutePath, history = h, step = if (isH3) 100 else 4, total = if (isH3) 100 else 4,
                        progress = if (isH3) 1f else u.progress,
                        status = "已生成：${f.name}（${width}×${height} · ${fps}fps · $frames 帧 · %.1f 秒${if (isH3) " · 带声音" else ""} · ${maxOf(1, f.length() / 1024)} KB）".format(frames.toFloat() / fps),
                    )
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
        // 3.7.209：通知聊天步骤卡里的视频缩略图重查文件，显示「视频已删除」而不是继续拿着失效的 VideoView。
        runCatching { com.iris.localai.ui.agent.GeneratedVideoRevision.bump() }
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
        val app = getApplication<Application>()
        runCatching { engines.cancel() }
        runCatching { RemoteVideoGen.get(app).cancel() }
        VideoJobService.stop(app)
        _ui.update { it.copy(running = false, status = "已停止") }
    }
}
