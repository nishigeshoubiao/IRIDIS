package com.iris.localai.agent.web

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Environment
import androidx.core.app.NotificationCompat
import com.iris.localai.I18n
import com.iris.localai.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

/**
 * 3.7.44：内置浏览器的下载器（自己下，不用系统 DownloadManager）。
 *
 * 为什么不用 DownloadManager：GitHub 的 archive zip 等地址会 302 到 codeload，DownloadManager
 * 遇到跨域重定向 + 自定义头时经常只建一个 0 字节文件就「完成」或卡住；而且工具拿不到真实进度和结果，
 * 智能体会误以为「已下载完成」。
 *
 * 这里在工具线程同步下载：跟随重定向、保留 UA/Cookie、校验 Content-Length、写 .part 再改名；
 * 进度同时暴露给界面（[state]，聊天页输入框上方显示进度条）和通知栏；失败会删掉半成品并返回真实原因。
 */
object IrisDownloads {
    enum class Status { IDLE, RUNNING, DONE, FAILED }
    data class State(
        val name: String = "",
        val done: Long = 0L,
        val total: Long = -1L,
        val status: Status = Status.IDLE,
        val message: String = "",
        val path: String = "",
    ) {
        val percent: Int get() = when {
            total > 0 -> ((done * 100) / total).toInt().coerceIn(0, 100)
            else -> -1
        }
    }

    private const val CHANNEL = "iris_browser_download"
    private const val MAX_REDIRECTS = 6
    private const val UA_PC = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val lock = Any()
    @Volatile private var notifSeq = 7400

    fun reset() { if (_state.value.status != Status.RUNNING) _state.value = State() }

    private fun dir(ctx: Context): File {
        val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "IRIDIS/downloads")
        if (!d.isDirectory) d.mkdirs()
        return d
    }

    private fun uniqueFile(d: File, raw: String): File {
        var name = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").trim().trim('.').ifEmpty { "iris_download_" + System.currentTimeMillis() }
        if (name.length > 120) {
            val ext = name.substringAfterLast('.', "")
            name = name.take(100) + if (ext.isNotEmpty() && ext.length <= 8) ".$ext" else ""
        }
        var f = File(d, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (f.exists() && n < 1000) { f = File(d, "$stem ($n)$ext"); n++ }
        return f
    }

    private fun fromDisposition(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        runCatching { Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(cd) }.getOrNull()?.let {
            return URLDecoder.decode(it.groupValues[1].trim().trim('"'), "UTF-8")
        }
        runCatching { Regex("filename\\s*=\\s*\"?([^\";]+)", RegexOption.IGNORE_CASE).find(cd) }.getOrNull()?.let {
            return it.groupValues[1].trim()
        }
        return null
    }

    private fun fromUrl(url: String): String {
        val u = runCatching { URL(url) }.getOrNull() ?: return "download.bin"
        val seg = u.path.substringAfterLast('/').trim()
        return if (seg.isNotEmpty()) URLDecoder.decode(seg, "UTF-8") else "download.bin"
    }

    private fun human(bytes: Long): String = when {
        bytes < 0 -> "未知大小"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / 1024.0 / 1024.0)
    }

    private fun notifyProgress(ctx: Context, id: Int, s: State, done: Boolean = false) {
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return@runCatching
            nm.createNotificationChannel(NotificationChannel(CHANNEL, I18n.s(R.string.v3744_dl_channel), NotificationManager.IMPORTANCE_LOW))
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_iris)
                .setOngoing(s.status == Status.RUNNING)
                .setOnlyAlertOnce(true)
                .setContentTitle(
                    when (s.status) {
                        Status.RUNNING -> I18n.s(R.string.v3744_dl_running)
                        Status.DONE -> I18n.s(R.string.v3744_dl_done)
                        Status.FAILED -> I18n.s(R.string.v3744_dl_failed)
                        else -> ""
                    }
                )
                .setContentText(if (s.status == Status.RUNNING) "${s.name} · ${s.percent.takeIf { it >= 0 }?.let { "$it%" } ?: human(s.done)}" else s.message)
            if (s.status == Status.RUNNING) {
                if (s.total > 0) b.setProgress(100, s.percent, false) else b.setProgress(0, 0, true)
            }
            nm.notify(id, b.build())
        }
    }

    /**
     * Downloads [url] into Download/IRIDIS/downloads and returns the final state (blocking — call on a worker thread).
     * Never throws: failures come back as Status.FAILED with a readable Chinese message.
     */
    fun download(ctx: Context, url: String, preferredName: String? = null, ua: String? = null, cookie: String? = null, referer: String? = null): State {
        val app = ctx.applicationContext ?: ctx
        val id = synchronized(lock) { notifSeq++ }
        var file: File? = null
        var part: File? = null
        var currentName = preferredName?.takeIf { it.isNotBlank() } ?: fromUrl(url)
        var st = State(name = currentName, status = Status.RUNNING, message = "准备下载…")
        _state.value = st
        notifyProgress(app, id, st)
        try {
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) error("不支持的下载地址：$url")
            val d = dir(app)
            var cur = URL(url)
            var code: Int
            var conn: HttpURLConnection
            var redirects = 0
            val initHost = cur.host
            while (true) {
                conn = (cur.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", ua ?: UA_PC)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Encoding", "identity")
                    if (cookie != null && cur.host.equals(initHost, true)) setRequestProperty("Cookie", cookie)
                    if (referer != null && cur.host.equals(initHost, true)) setRequestProperty("Referer", referer)
                }
                code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) error("HTTP $code（无跳转地址）")
                    if (++redirects > MAX_REDIRECTS) error("跳转次数过多")
                    cur = URL(cur, loc)
                    continue
                }
                break
            }
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText().take(160) } }.getOrNull().orEmpty()
                conn.disconnect()
                error("HTTP $code" + if (err.isNotBlank()) "：${err.replace(Regex("\\s+"), " ")}" else "")
            }
            val cd = conn.getHeaderField("Content-Disposition")
            val ct = conn.getContentType().orEmpty()
            val total = conn.contentLengthLong
            if (preferredName.isNullOrBlank()) {
                fromDisposition(cd)?.let { currentName = it }
                // GitHub archive 链接可能没有扩展名；按类型补 .zip
                if (!currentName.contains('.') && ct.contains("zip", true)) currentName = "$currentName.zip"
            }
            val target = uniqueFile(d, currentName)
            file = target
            part = File(d, target.name + ".part")
            if (part.exists()) part.delete()
            var done = 0L
            var lastNotify = 0L
            conn.inputStream.use { ins ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastNotify > 200) {
                            lastNotify = now
                            val s = State(name = target.name, done = done, total = total, status = Status.RUNNING, message = "正在下载…")
                            _state.value = s
                            notifyProgress(app, id, s)
                        }
                    }
                }
            }
            conn.disconnect()
            if (done <= 0L) error("服务器返回空文件（0 字节）")
            if (total > 0 && done != total) error("下载不完整：收到 $done / $total 字节")
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                // 重命名失败就直接拷贝
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            val s = State(name = target.name, done = done, total = if (total > 0) total else done, status = Status.DONE, message = "已下载：Download/IRIDIS/downloads/${target.name}（${human(done)}）", path = target.absolutePath)
            _state.value = s
            notifyProgress(app, id, s)
            return s
        } catch (t: Throwable) {
            runCatching { part?.delete() }
            val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            val s = State(name = currentName, status = Status.FAILED, message = "下载失败：$reason")
            _state.value = s
            notifyProgress(app, id, s)
            return s
        }
    }
}
