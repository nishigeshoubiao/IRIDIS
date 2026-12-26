package com.iris.localai.imagegen

import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.videogen.H3VideoEngine
import com.iris.localai.videogen.SdVideoEngine
import com.iris.localai.videogen.VideoCatalog
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * 生图独立进程: every generation (sd.cpp GPU/CPU/NPU and the QNN SD1.5 graphs) runs in the
 * `:imagegen` process. A native crash (OpenCL driver, Hexagon, OOM kill) now ends only that process:
 * the chat, the agent, the terminal and the local API keep running, and the 生图 page shows an error.
 * The GPU / HTP crash markers SdCppEngine writes before each attempt are files, so the next
 * attempt (in a fresh process) still falls back to CPU as before.
 *
 * Protocol (Messenger, one generation at a time): GENERATE(bundle) → PROGRESS(step,total)* → RESULT(path | error).
 * The PNG goes through a file in cacheDir/imagegen-out (a Binder transaction is limited to ~1 MB).
 */
object ImageGenIpc {
    const val GENERATE = 1
    const val CANCEL = 2
    const val RELEASE = 3
    const val RELEASE_WHEN_IDLE = 4
    /** 3.7.101: synchronous release (ack after nativeFree) before reloading the chat model. */
    const val RELEASE_SYNC = 5
    const val RELEASED = 6
    const val PROGRESS = 10
    const val RESULT = 11
    /** 2.7.1：预览帧（arg1 = 宽，arg2 = 高，data["px"] = ARGB）。 */
    const val PREVIEW = 12
    /** 3.7.120：AI 视频直接生成（Wan 2.2 Turbo 5B / 14B I2V），在本进程跑 libstable-diffusion.so 的视频 C API。 */
    const val VIDEO_GENERATE = 20
    const val VIDEO_CANCEL = 21
    /** 视频阶段状态文案（data["status"]）。 */
    const val VIDEO_STATUS = 22

    const val ERR_GENERIC = 0
    const val ERR_LOW_MEMORY = 1

    fun isImageGenProcess(): Boolean =
        android.os.Build.VERSION.SDK_INT >= 28 && android.app.Application.getProcessName().endsWith(":imagegen")

    fun toBundle(req: ImageRequest, modelId: String, forceOnce: Boolean) = Bundle().apply {
        putString("prompt", req.prompt); putString("negative", req.negative)
        putInt("width", req.width); putInt("height", req.height); putInt("steps", req.steps)
        putFloat("cfg", req.cfg); putLong("seed", req.seed); putString("init", req.initImagePath)
        putFloat("strength", req.strength); putString("model", modelId); putBoolean("force", forceOnce); putBoolean("lowMem", req.lowMem)
        putStringArray("loraPaths", req.loras.map { it.path }.toTypedArray())
        putFloatArray("loraScales", FloatArray(req.loras.size) { req.loras[it].scale })
    }

    fun requestOf(b: Bundle) = ImageRequest(
        prompt = b.getString("prompt").orEmpty(), negative = b.getString("negative").orEmpty(),
        width = b.getInt("width"), height = b.getInt("height"), steps = b.getInt("steps"),
        cfg = b.getFloat("cfg"), seed = b.getLong("seed"), initImagePath = b.getString("init"),
        strength = b.getFloat("strength"), lowMem = b.getBoolean("lowMem", false),
        loras = run {
            val p = b.getStringArray("loraPaths").orEmpty(); val sc = b.getFloatArray("loraScales") ?: FloatArray(0)
            p.indices.map { LoraUse(p[it], sc.getOrElse(it) { 1f }) }
        },
    )
}

/** Runs in `:imagegen`. */
class ImageGenService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val thread = HandlerThread("iris-imagegen-ipc").apply { start() }
    private var job: Job? = null
    private var videoJob: Job? = null
    private val engines by lazy { ImageGenEngines.get(this) }

    private val messenger by lazy { Messenger(Handler(thread.looper) { msg -> handle(msg); true }) }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(msg: Message) {
        when (msg.what) {
            ImageGenIpc.GENERATE -> {
                val reply = msg.replyTo ?: return
                val b = msg.data
                job = scope.launch { run(b, reply) }
            }
            ImageGenIpc.CANCEL -> engines.cancel()
            ImageGenIpc.RELEASE -> scope.launch { runCatching { engines.release() } }
            ImageGenIpc.RELEASE_WHEN_IDLE -> runCatching { engines.releaseWhenIdle() }
            ImageGenIpc.RELEASE_SYNC -> {
                val reply = msg.replyTo
                scope.launch {
                    runCatching { engines.release() }
                    reply?.let { runCatching { it.send(Message.obtain(null, ImageGenIpc.RELEASED)) } }
                }
            }
            ImageGenIpc.VIDEO_GENERATE -> {
                val reply = msg.replyTo ?: return
                val b = msg.data
                if (job?.isActive == true || videoJob?.isActive == true) {
                    val out = Message.obtain(null, ImageGenIpc.RESULT)
                    out.data = Bundle().apply { putString("error", "已有一个生成任务在进行，请等它结束或先取消") }
                    runCatching { reply.send(out) }
                    return
                }
                videoJob = scope.launch { runVideo(b, reply) }
            }
            ImageGenIpc.VIDEO_CANCEL -> {
                SdVideoEngine.cancel()
                H3VideoEngine.cancel()
            }
        }
    }

    /** 3.7.120：Wan 视频生成（libstable-diffusion.so 视频 C API），结果直接写 MP4 文件路径返回。 */
    private suspend fun runVideo(b: Bundle, reply: Messenger) {
        val replyProgress: (Int, Int) -> Unit = { step, total ->
            runCatching { reply.send(Message.obtain(null, ImageGenIpc.PROGRESS, step, total)) }
        }
        val replyStatus: (String) -> Unit = { text ->
            runCatching {
                reply.send(Message.obtain(null, ImageGenIpc.VIDEO_STATUS).apply {
                    data = Bundle().apply { putString("status", text) }
                })
            }
        }
        val modelId = b.getString("model").orEmpty()
        val result: Result<File> = runCatching {
            if (modelId == VideoCatalog.MINIMAX_H3_FAST.id) {
                H3VideoEngine.generate(
                    context = this@ImageGenService,
                    modelId = modelId,
                    prompt = b.getString("prompt").orEmpty(),
                    negative = b.getString("negative").orEmpty(),
                    width = b.getInt("width"),
                    height = b.getInt("height"),
                    frames = b.getInt("frames"),
                    fps = b.getInt("fps"),
                    seed = b.getLong("seed"),
                    sampler = b.getString("sampler").orEmpty(),
                    initImagePath = b.getString("init"),
                    useCpu = b.getBoolean("useCpu", false),
                    onProgress = replyProgress,
                    onStatus = replyStatus,
                )
            } else {
                SdVideoEngine.generate(
                    context = this@ImageGenService,
                    modelId = modelId,
                    prompt = b.getString("prompt").orEmpty(),
                    negative = b.getString("negative").orEmpty(),
                    width = b.getInt("width"),
                    height = b.getInt("height"),
                    frames = b.getInt("frames"),
                    fps = b.getInt("fps"),
                    seed = b.getLong("seed"),
                    sampler = b.getString("sampler").orEmpty(),
                    initImagePath = b.getString("init"),
                    useCpu = b.getBoolean("useCpu", false),
                    onProgress = replyProgress,
                    onStatus = replyStatus,
                )
            }
        }
        val out = Message.obtain(null, ImageGenIpc.RESULT)
        out.data = Bundle().apply {
            result.onSuccess { f -> putString("path", f.absolutePath) }
                .onFailure { e -> putString("error", e.message ?: e.javaClass.simpleName) }
        }
        runCatching { reply.send(out) }
    }

    private suspend fun run(b: Bundle, reply: Messenger) {
        val id = b.getString("model").orEmpty()
        val model = ImageCatalog.all.firstOrNull { it.id == id } ?: ImageCatalog.byId(id)
        val result: Result<ByteArray> = if (model == null) Result.failure(IllegalStateException("unknown model $id")) else {
            if (b.getBoolean("force")) engines.sdEngine().forceOnce = true
            // 实时预览：每步一帧发回主进程
            PreviewHub.sink = { f ->
                runCatching { reply.send(Message.obtain(null, ImageGenIpc.PREVIEW, f.width, f.height).apply { data = Bundle().apply { putIntArray("px", f.argb) } }) }
            }
            try {
                engines.generateLocal(ImageGenIpc.requestOf(b), model) { step, total ->
                    runCatching { reply.send(Message.obtain(null, ImageGenIpc.PROGRESS, step, total)) }
                }
            } finally { PreviewHub.sink = null }
        }
        val out = Message.obtain(null, ImageGenIpc.RESULT)
        out.data = Bundle().apply {
            result.onSuccess { png ->
                val dir = File(cacheDir, "imagegen-out").apply { mkdirs() }
                val f = File(dir, "out-${System.nanoTime()}.png")
                runCatching { f.writeBytes(png) }.onSuccess { putString("path", f.path) }
                    .onFailure { putString("error", it.message ?: it.javaClass.simpleName) }
            }.onFailure { e ->
                putString("error", e.message ?: e.javaClass.simpleName)
                putInt("kind", if (e is SdRules.LowMemory) ImageGenIpc.ERR_LOW_MEMORY else ImageGenIpc.ERR_GENERIC)
            }
        }
        runCatching { reply.send(out) }
    }

    override fun onDestroy() {
        runCatching { SdVideoEngine.release() }
        runCatching { H3VideoEngine.release() }
        runCatching { engines.release() }
        thread.quitSafely()
        super.onDestroy()
    }
}

/** Main-process client of [ImageGenService]. */
class RemoteImageGen(private val context: Context) {
    class ProcessDied(message: String) : IllegalStateException(message)

    private val lock = Mutex()
    private val replies = HandlerThread("iris-imagegen-client").apply { start() }
    @Volatile private var service: Messenger? = null
    @Volatile private var onDeath: (() -> Unit)? = null
    @Volatile var busy = false
        private set

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = binder?.let { Messenger(it) }
            binder?.runCatching { linkToDeath({ service = null; onDeath?.invoke() }, 0) }
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null; onDeath?.invoke() }
        override fun onBindingDied(name: ComponentName?) {
            service = null; onDeath?.invoke()
            runCatching { context.unbindService(this) }; bound = false
        }
    }
    @Volatile private var bound = false

    private suspend fun connect(): Messenger? {
        service?.let { return it }
        if (!bound) {
            bound = runCatching {
                context.bindService(Intent(context, ImageGenService::class.java), conn,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            }.getOrDefault(false)
            if (!bound) return null
        }
        return withTimeoutOrNull(10_000) {
            while (service == null) kotlinx.coroutines.delay(20)
            service
        }
    }

    suspend fun generate(req: ImageRequest, model: ImageModel, forceOnce: Boolean, onProgress: (Int, Int) -> Unit,
                         onPreview: (PreviewFrame) -> Unit = {}): Result<ByteArray> = lock.withLock {
        val svc = connect() ?: return@withLock Result.failure(ProcessDied(I18n.s(R.string.imagegen_proc_start_failed)))
        busy = true
        val startedAt = System.currentTimeMillis()
        try {
            suspendCancellableCoroutine<Result<ByteArray>> { cont ->
                // 3.7.124：与视频一样，子进程死亡时 linkToDeath / onServiceDisconnected / RESULT 可能并发到达，只结算一次。
                val done = java.util.concurrent.atomic.AtomicBoolean(false)
                val finish: (Result<ByteArray>) -> Unit = { r ->
                    if (done.compareAndSet(false, true)) {
                        onDeath = null
                        if (cont.isActive) cont.resume(r)
                    }
                }
                val handler = Handler(replies.looper) { msg ->
                    when (msg.what) {
                        ImageGenIpc.PROGRESS -> onProgress(msg.arg1, msg.arg2)
                        ImageGenIpc.PREVIEW -> msg.data?.getIntArray("px")?.takeIf { it.size == msg.arg1 * msg.arg2 }
                            ?.let { runCatching { onPreview(PreviewFrame(msg.arg1, msg.arg2, it)) } }
                        ImageGenIpc.RESULT -> {
                            val d = msg.data
                            val path = d.getString("path")
                            val r: Result<ByteArray> = if (path != null) {
                                val f = File(path)
                                runCatching { f.readBytes() }.also { f.delete() }
                            } else {
                                val err = d.getString("error") ?: "?"
                                Result.failure(if (d.getInt("kind") == ImageGenIpc.ERR_LOW_MEMORY) SdRules.LowMemory(err) else IllegalStateException(err))
                            }
                            finish(r)
                        }
                    }
                    true
                }
                onDeath = {
                    val why = ImageGenExit.describe(context, startedAt)
                    finish(Result.failure(ProcessDied(
                        if (why != null) "${I18n.s(R.string.imagegen_proc_died)}（$why）" else I18n.s(R.string.imagegen_proc_died)
                    )))
                }
                cont.invokeOnCancellation {
                    if (done.compareAndSet(false, true)) onDeath = null
                    cancel()
                }
                val m = Message.obtain(null, ImageGenIpc.GENERATE).apply {
                    data = ImageGenIpc.toBundle(req, model.id, forceOnce); replyTo = Messenger(handler)
                }
                runCatching { svc.send(m) }.onFailure { onDeath?.invoke() }
            }
        } finally { busy = false }
    }

    private fun post(what: Int) { runCatching { service?.send(Message.obtain(null, what)) } }
    fun cancel() = post(ImageGenIpc.CANCEL)
    fun release() = post(ImageGenIpc.RELEASE)
    fun releaseWhenIdle() = post(ImageGenIpc.RELEASE_WHEN_IDLE)

    /**
     * 3.7.101: wait until `:imagegen` has actually freed the image model (nativeFree) before the
     * 20+ GB chat model is loaded back. Previously release was fire-and-forget + 800ms sleep:
     * the chat model reloaded while MOSS still held memory.
     */
    suspend fun releaseBlocking(timeoutMs: Long = 15_000L): Boolean {
        val svc = service ?: return true
        val ok = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val handler = Handler(replies.looper) { msg ->
                    if (msg.what == ImageGenIpc.RELEASED) {
                        if (cont.isActive) cont.resume(true)
                        true
                    } else false
                }
                val m = Message.obtain(null, ImageGenIpc.RELEASE_SYNC).apply { replyTo = Messenger(handler) }
                runCatching { svc.send(m) }.onFailure { if (cont.isActive) cont.resume(false) }
            }
        } ?: false
        // 3.7.102：不再 unbindService 销毁重建生图服务，保持原连接（只等 nativeFree 完成），避免服务重建时状态异常。
        return ok
    }

    companion object {
        @Volatile private var instance: RemoteImageGen? = null
        fun get(context: Context): RemoteImageGen =
            instance ?: synchronized(this) { instance ?: RemoteImageGen(context.applicationContext).also { instance = it } }
    }
}
