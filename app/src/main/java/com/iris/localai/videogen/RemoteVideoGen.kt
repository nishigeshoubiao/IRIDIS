package com.iris.localai.videogen

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import com.iris.localai.imagegen.ImageGenIpc
import com.iris.localai.imagegen.ImageGenService
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * 3.7.120：主进程客户端，把视频生成请求发给 `:imagegen` 进程的 [ImageGenService]（与生图隔离，native 崩溃不拖死主 App）。
 */
class RemoteVideoGen private constructor(private val context: Context) {
    class ProcessDied(message: String) : IllegalStateException(message)

    private val lock = Mutex()
    private val replies = HandlerThread("iris-videogen-client").apply { start() }
    @Volatile private var service: Messenger? = null
    @Volatile private var onDeath: (() -> Unit)? = null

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
            while (service == null) delay(20)
            service
        }
    }

    suspend fun generate(
        args: Bundle,
        onProgress: (Int, Int) -> Unit,
        onStatus: (String) -> Unit,
    ): Result<File> = lock.withLock {
        val svc = connect() ?: return@withLock Result.failure(ProcessDied("无法启动视频生成进程"))
        val startedAt = System.currentTimeMillis()
        try {
            suspendCancellableCoroutine<Result<File>> { cont ->
                // 3.7.124：linkToDeath、onServiceDisconnected、onBindingDied 和 RESULT 可能在不同线程同时到达；
                // 以前每个都 cont.resume()，第二次就会抛「Already resumed」把主进程也带崩。现在只允许结算一次。
                val done = java.util.concurrent.atomic.AtomicBoolean(false)
                val finish: (Result<File>) -> Unit = { r ->
                    if (done.compareAndSet(false, true)) {
                        onDeath = null
                        if (cont.isActive) cont.resume(r)
                    }
                }
                val handler = Handler(replies.looper) { msg ->
                    when (msg.what) {
                        ImageGenIpc.PROGRESS -> onProgress(msg.arg1, msg.arg2)
                        ImageGenIpc.VIDEO_STATUS -> msg.data?.getString("status")?.let(onStatus)
                        ImageGenIpc.RESULT -> {
                            val d = msg.data
                            val path = d?.getString("path")
                            val r: Result<File> = if (path != null) Result.success(File(path))
                            else Result.failure(IllegalStateException(d?.getString("error") ?: "视频生成失败"))
                            finish(r)
                        }
                    }
                    true
                }
                onDeath = {
                    val why = com.iris.localai.imagegen.ImageGenExit.describe(context, startedAt)
                    finish(Result.failure(ProcessDied(
                        if (why != null) "视频生成进程已退出：$why" else "视频生成进程已退出（可能内存不足或 NPU 崩溃）"
                    )))
                }
                cont.invokeOnCancellation {
                    if (done.compareAndSet(false, true)) onDeath = null
                    cancel()
                }
                val m = Message.obtain(null, ImageGenIpc.VIDEO_GENERATE).apply {
                    data = args; replyTo = Messenger(handler)
                }
                runCatching { svc.send(m) }.onFailure { onDeath?.invoke() }
            }
        } finally {
            // 重新绑定连接状态：服务可能被系统回收
        }
    }

    fun cancel() {
        runCatching { service?.send(Message.obtain(null, ImageGenIpc.VIDEO_CANCEL)) }
    }

    companion object {
        @Volatile private var instance: RemoteVideoGen? = null
        fun get(context: Context): RemoteVideoGen =
            instance ?: synchronized(this) { instance ?: RemoteVideoGen(context.applicationContext).also { instance = it } }
    }
}
