package com.iris.localai.ui.agent

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Environment
import android.util.LruCache
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.iris.localai.IrisApp
import com.iris.localai.ui.markdown.ImageRefs
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 3.7.209：AI 视频页删除视频时递增版本号，聊天步骤卡里的视频缩略图据此立刻重查文件，
 * 显示「视频已删除」占位而不是继续握着失效的 VideoView 弹系统「无法播放此视频」。
 */
object GeneratedVideoRevision {
    val version = MutableStateFlow(0L)
    fun bump() { version.value = version.value + 1L }
}

/**
 * 3.7.209：聊天生成视频（workspace 相对路径 videos/VID_*.mp4）的容错解析。
 * 旧版只按单个 workspace 根 + ImageRefs.resolveLocal 查一次，模型切回/页面重建后若根目录或
 * 文件位置对不上就退回相对路径，VideoView 直接报「无法播放此视频」。这里按所有可能根目录找，
 * 并且要求文件真实存在且非空。
 */
internal fun resolveGeneratedVideo(ctx: Context, raw: String): File? {
    val p = raw.trim().replace('\\', '/')
    if (p.isEmpty()) return null
    val app = ctx.applicationContext as? IrisApp
    val roots = LinkedHashSet<File>()
    runCatching { app?.container?.agent?.workspace?.value?.root }.getOrNull()?.let { roots.add(it) }
    runCatching { app?.container?.agent?.appRoot }.getOrNull()?.let { roots.add(it) }
    roots.add(File(ctx.filesDir, "workspace"))
    roots.add(File(ctx.cacheDir, "shared"))
    runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()?.let {
        roots.add(File(it, "IRIDIS/workspace"))
        roots.add(File(it, "IRIDIS"))
    }
    val rel = runCatching { ImageRefs.workspaceRelative(p) }.getOrNull() ?: p
    val name = File(p).name
    val candidates = buildList {
        if (p.startsWith("/")) add(File(p))
        for (r in roots) {
            if (rel.isNotEmpty() && !rel.startsWith("/")) add(File(r, rel))
            if (name.isNotEmpty()) add(File(r, name))
        }
    }
    return candidates.firstOrNull { f ->
        runCatching { f.isFile && f.length() > 0L && f.canRead() }.getOrDefault(false)
    }?.let { runCatching { it.canonicalFile }.getOrDefault(it) }
}

private data class VideoPreviewState(
    val file: File? = null,
    val frame: Bitmap? = null,
    val checked: Boolean = false,
)

/** 小缓存：同一路径 + 大小 + 修改时间只抽一次首帧。 */
private object VideoFrameCache {
    private val cache = LruCache<String, Bitmap>(10)

    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bmp: Bitmap) { cache.put(key, bmp) }
}

private fun loadFirstFrame(file: File): Bitmap? {
    val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
    VideoFrameCache.get(key)?.let { return it }
    val mmr = MediaMetadataRetriever()
    return try {
        mmr.setDataSource(file.absolutePath)
        val bmp = if (Build.VERSION.SDK_INT >= 27) {
            // 原视频只有 512×288，抽一帧 512 宽足够，省内存。
            runCatching { mmr.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 512, 288) }.getOrNull()
                ?: mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } else {
            mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } ?: runCatching { mmr.frameAtTime }.getOrNull()
        if (bmp != null) VideoFrameCache.put(key, bmp)
        bmp
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { mmr.release() }
    }
}

/**
 * 3.7.209：工具生成 MP4 的聊天内预览。
 * 列表里只画静态首帧缩略图（MediaMetadataRetriever）+ 播放按钮，不再在 LazyColumn 里直接塞
 * VideoView——模型切回/重组时 VideoView 很容易停在黑屏，点开还会被系统弹「无法播放此视频」。
 * 点击后打开自带错误处理的播放对话框；文件被删除（例如在 AI 视频页删掉）时只显示「视频已删除」。
 */
@Composable
internal fun GeneratedVideoThumb(path: String) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val deletedVersion by GeneratedVideoRevision.version.collectAsState()
    var resumeTick by remember { mutableStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var state by remember(path) { mutableStateOf(VideoPreviewState()) }
    LaunchedEffect(path, deletedVersion, resumeTick) {
        val f = withContext(Dispatchers.IO) { resolveGeneratedVideo(ctx.applicationContext, path) }
        if (f == null) {
            state = VideoPreviewState(file = null, frame = null, checked = true)
        } else {
            val bmp = withContext(Dispatchers.IO) { loadFirstFrame(f) }
            state = VideoPreviewState(file = f, frame = bmp, checked = true)
        }
    }

    var open by remember(path) { mutableStateOf(false) }
    val file = state.file
    val exists = file != null

    Box(
        modifier = Modifier
            .width(200.dp)
            .aspectRatio(16f / 9f)
            .clip(IrisRadius.mediumShape)
            .background(Color.Black)
            .then(if (exists) Modifier.clickable(onClickLabel = "播放视频") { open = true } else Modifier),
    ) {
        when {
            !state.checked -> Unit
            !exists -> {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("视频已删除", style = IrisType.caption, color = Iris.colors.textSecondary, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(2.dp))
                    Text("文件不在工作区里了", style = IrisType.caption, color = Iris.colors.textTertiary, textAlign = TextAlign.Center)
                }
            }
            else -> {
                state.frame?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "视频预览",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                // 中间播放按钮
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.PlayArrow, contentDescription = "播放",
                        tint = Color.White, modifier = Modifier.size(26.dp),
                    )
                }
            }
        }
    }

    if (open && file != null) {
        GeneratedVideoPlayerDialog(abs = file.absolutePath, onClose = { open = false })
    }
}

@Composable
private fun GeneratedVideoPlayerDialog(abs: String, onClose: () -> Unit) {
    var failed by remember(abs) { mutableStateOf(false) }
    var prepared by remember(abs) { mutableStateOf(false) }
    var playing by remember(abs) { mutableStateOf(true) }
    val c = Iris.colors

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    AndroidView(
                        factory = { v ->
                            VideoView(v).apply {
                                setVideoPath(abs)
                                // 必须自己吃掉错误：默认返回 false 会弹系统对话框「无法播放此视频」。
                                setOnErrorListener { _, _, _ ->
                                    failed = true
                                    playing = false
                                    true
                                }
                                setOnPreparedListener { mp ->
                                    prepared = true
                                    mp.isLooping = true
                                    start()
                                    playing = true
                                }
                                setOnClickListener {
                                    if (isPlaying) { pause(); playing = false } else { start(); playing = true }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                    )
                    if (failed) {
                        Column(
                            modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.88f)).padding(16.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("无法播放此视频", style = IrisType.label, color = Color.White, textAlign = TextAlign.Center)
                            Spacer(Modifier.height(6.dp))
                            Text("文件可能已损坏或被删除", style = IrisType.caption, color = Color.White.copy(alpha = 0.72f), textAlign = TextAlign.Center)
                        }
                    } else if (prepared && !playing) {
                        Box(
                            modifier = Modifier.size(54.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = "继续播放", tint = Color.White, modifier = Modifier.size(32.dp))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    if (failed) "关闭" else "点击画面暂停/继续",
                    style = IrisType.label, color = Color.White, textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clip(IrisRadius.pillShape)
                        .background(c.surfaceVariant.copy(alpha = 0.65f))
                        .clickable(onClick = onClose)
                        .padding(horizontal = 22.dp, vertical = 10.dp),
                )
            }
        }
    }
}
