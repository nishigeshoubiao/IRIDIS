package com.iris.localai.agent.web

import com.iris.localai.ui.markdown.ThreeAssets
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder

/**
 * 3.7.111: tiny loopback-only static file server used to preview local HTML written by the agent.
 *
 * WebView 不能直接用 file:// 打开带相对脚本的网页：ES module / fetch / XHR 在 file:// 源下会被
 * CORS 拦截；而旧的 normalizeUrl 还会把 file:// 误当成域名（https://file:///…）导致
 * `Unable to resolve host "file"`。这里把本地页面映射到 http://127.0.0.1:<临时端口>/，让相对
 * JS/CSS/JSON/图片和普通网页一样同源加载。只监听回环地址、只读文件；根目录切换时关闭旧 socket。
 */
object LocalPreviewServer {
    /** 3.7.117: stable preview port so old 127.0.0.1 links and the browser page survive app restarts when possible. */
    private const val PREFERRED_PORT = 42349

    /** 3.7.197：是否为本地预览页地址（回环地址）；本地页必须用响应式视口，不能再被强制成桌面 1280 宽。 */
    fun isLocalPreviewUrl(url: String?): Boolean {
        val u = url?.trim()?.lowercase() ?: return false
        return u.startsWith("http://127.0.0.1:") || u.startsWith("http://localhost:")
    }

    /** 3.7.197：本地预览/小窗共用的响应式 viewport；页面按实际窗口宽度排版，挂到小窗时 resize 才会真正改变 innerWidth。 */
    internal const val RESPONSIVE_VIEWPORT = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1\">"
    private class Serving(val root: File, val socket: ServerSocket, val port: Int)
    private val lock = Any()
    private var current: Serving? = null

    /**
     * 3.7.200：内置预览也用离线单文件模式——把 three 和页面用到的 addons 内联成 data: URL 后直接服务，
     * 不再依赖 WebView 拦截 https://iridis.local 或外部 CDN（外部浏览器能打开的离线页面，内置预览同样能打开）。
     * 由 IrisApp.onCreate 注入读取 assets/three 的实现；为空时退回旧的 hookHtml 本地拦截模式。
     */
    @Volatile var assetReader: ((String) -> ByteArray?)? = null

    /** 返回 [file] 在本地预览服务器上的 URL；优先以 [preferRoot]（智能体工作区）为根。 */
    fun urlFor(file: File, preferRoot: File? = null): String {
        val canonical = file.canonicalFile
        val ws = preferRoot?.canonicalFile
        val root = when {
            ws != null && (canonical == ws || canonical.path.startsWith(ws.path + File.separator)) -> ws
            canonical.parentFile != null -> canonical.parentFile!!
            else -> canonical
        }
        val srv = synchronized(lock) { ensure(root) }
        val rel = runCatching { canonical.relativeTo(root).invariantSeparatorsPath }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: canonical.name
        return "http://127.0.0.1:${srv.port}/" + rel.split('/').filter { it.isNotEmpty() }.joinToString("/") { enc(it) }
    }

    private fun ensure(root: File): Serving {
        current?.takeIf { it.root == root && !it.socket.isClosed }?.let { return it }
        current?.let { runCatching { it.socket.close() } }
        val addr = InetAddress.getByName("127.0.0.1")
        val ss = runCatching {
            ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(addr, PREFERRED_PORT), 32) }
        }.getOrElse { ServerSocket(0, 32, addr) }
        val srv = Serving(root, ss, ss.localPort)
        current = srv
        Thread({ acceptLoop(ss, root) }, "iris-local-preview").apply { isDaemon = true; start() }
        return srv
    }

    private fun acceptLoop(ss: ServerSocket, root: File) {
        while (!ss.isClosed) {
            val socket = try { ss.accept() } catch (_: Exception) { break }
            Thread({
                try { handle(socket, root) } catch (_: Exception) { /* client went away */ }
                runCatching { socket.close() }
            }, "iris-preview-conn").apply { isDaemon = true; start() }
        }
    }

    private fun handle(socket: java.net.Socket, root: File) {
        socket.soTimeout = 5_000
        val input = BufferedInputStream(socket.getInputStream())
        val out = BufferedOutputStream(socket.getOutputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        if (method != "GET" && method != "HEAD") {
            error(out, method, 405, "Method Not Allowed")
            return
        }
        var range: String? = null
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (line.lowercase().startsWith("range:")) range = line.substringAfter(':').trim()
        }
        val rawTarget = parts[1].substringBefore('#')
        val queryless = rawTarget.substringBefore('?')
        val decoded = try { URLDecoder.decode(queryless.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { queryless }
        val segs = decoded.trimStart('/').split('/').filter { it.isNotEmpty() && it != "." }
        if (segs.any { it == ".." || '\u0000' in it || '\\' in it }) {
            error(out, method, 400, "Bad Request")
            return
        }
        var file = if (segs.isEmpty()) root else File(root, segs.joinToString(File.separator))
        file = runCatching { file.canonicalFile }.getOrNull() ?: run { error(out, method, 404, "Not Found"); return }
        if (file != root && !file.path.startsWith(root.path + File.separator)) {
            error(out, method, 403, "Forbidden")
            return
        }
        if (file.isDirectory) file = File(file, "index.html").canonicalFile
        if (!file.isFile || !file.canRead()) {
            error(out, method, 404, "Not Found")
            return
        }
        // 3.7.116: local HTML gets the error hook injected (served copy only; the source file is untouched).
        val hooked: ByteArray? = if (isHtml(file.name)) runCatching { hookHtml(file.readBytes()) }.getOrNull() else null
        val total = hooked?.size?.toLong() ?: file.length()
        var start = 0L
        var end = if (total > 0) total - 1 else 0L
        var partial = false
        if (range != null && range.startsWith("bytes=", ignoreCase = true)) {
            val spec = range.substringAfter('=').substringBefore(',').trim()
            val a = spec.substringBefore('-').trim()
            val b = spec.substringAfter('-', "").trim()
            if (a.isEmpty() && b.isNotEmpty()) {
                val n = b.toLongOrNull() ?: 0L
                start = (total - n).coerceAtLeast(0)
                partial = nowValid(start, total)
            } else if (a.isNotEmpty()) {
                val s = a.toLongOrNull()
                val e = if (b.isEmpty()) total - 1 else b.toLongOrNull()
                if (s != null && s >= total && total > 0) {
                    error(out, method, 416, "Range Not Satisfiable")
                    return
                }
                if (s != null && e != null && s >= 0 && e >= s) {
                    start = s
                    end = e.coerceAtMost(if (total > 0) total - 1 else 0)
                    partial = nowValid(start, total)
                }
            }
        }
        val length = if (total == 0L) 0L else (end - start + 1).coerceAtLeast(0)
        val status = if (partial) "206 Partial Content" else "200 OK"
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(mime(file.name)).append("\r\n")
            append("Content-Length: ").append(length).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (partial) append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (method == "HEAD") { out.flush(); return }
        if (length > 0 && hooked != null) {
            out.write(hooked, start.toInt(), length.toInt())
        } else if (length > 0) {
            FileInputStream(file).use { fis ->
                val ch = fis.channel
                ch.position(start)
                val buf = ByteArray(64 * 1024)
                var remain = length
                while (remain > 0) {
                    val n = fis.read(buf, 0, minOf(buf.size.toLong(), remain).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remain -= n
                }
            }
        }
        out.flush()
    }

    private fun nowValid(start: Long, total: Long) = total > 0 && start in 0 until total

    private fun error(out: BufferedOutputStream, method: String, code: Int, text: String) {
        val body = "$code $text\n".toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $text\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (method != "HEAD") out.write(body)
        out.flush()
    }

    /** Reads one ISO-8859-1 HTTP line (CRLF/LF); null on EOF before any byte. */
    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var any = false
        while (true) {
            val c = input.read()
            if (c < 0) return if (any) sb.toString() else null
            any = true
            if (c == '\n'.code) break
            if (c != '\r'.code) {
                if (sb.length < 8192) sb.append(c.toChar())
            }
        }
        return sb.toString()
    }

    private fun mime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html", "htm", "xhtml" -> "text/html; charset=utf-8"
        "js", "mjs", "cjs" -> "text/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "json", "map" -> "application/json; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "ico" -> "image/x-icon"
        "wasm" -> "application/wasm"
        "txt", "md", "csv", "log" -> "text/plain; charset=utf-8"
        "xml" -> "application/xml; charset=utf-8"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        else -> "application/octet-stream"
    }

    /**
     * 3.7.116: injected into served HTML so script errors / failed local resources are visible
     * (red overlay + window.__irisJsErrors), instead of leaving a silent blank canvas page.
     */
    private val ERROR_HOOK = """<script>(function(){
if(window.__irisErrHook)return;window.__irisErrHook=true;
var errs=[];window.__irisJsErrors=errs;
function show(msg){
  try{
    msg=String(msg||'\u672a\u77e5\u811a\u672c\u9519\u8bef').slice(0,1600);
    if(errs.indexOf(msg)<0)errs.push(msg);
    var el=document.getElementById('__iris_err_box');
    if(!el){el=document.createElement('div');el.id='__iris_err_box';el.style.cssText='position:fixed;left:0;right:0;bottom:0;z-index:2147483647;background:#8b0000;color:#fff;font:12px/1.35 monospace;padding:8px 10px;white-space:pre-wrap;word-break:break-all;max-height:42%;overflow:auto;box-shadow:0 -2px 8px rgba(0,0,0,.5)';}
    if(!el.parentNode){(document.body||document.documentElement).appendChild(el);}
    el.textContent='\u9875\u9762\u811a\u672c\u9519\u8bef\uff1a\n'+errs.join('\n');
  }catch(e){}
}
function report(msg,url,line){
  var shown=false;
  function put(s){if(shown)return;shown=true;show(s);}
  var timer=setTimeout(function(){put(msg);},1800);
  if(!url||!line){clearTimeout(timer);put(msg);return;}
  try{
    fetch(url,{cache:'no-store'}).then(function(r){return r.ok?r.text():'';}).then(function(t){
      clearTimeout(timer);
      if(!t){put(msg);return;}
      var ls=t.split(/\r?\n/);var a=Math.max(1,line-6),b=Math.min(ls.length,line+6);var out=[];
      for(var i=a;i<=b;i++)out.push((i===line?'>> ':'   ')+i+': '+ls[i-1].slice(0,220));
      put(msg+'\n'+out.join('\n'));
    }).catch(function(){clearTimeout(timer);put(msg);});
  }catch(x){clearTimeout(timer);put(msg);}
}
window.addEventListener('error',function(e){
  try{
    var t=e.target;
    if(t&&t!==window&&t!==document&&(t.tagName==='SCRIPT'||t.tagName==='LINK'||t.tagName==='IMG')){
      show('\u8d44\u6e90\u52a0\u8f7d\u5931\u8d25: '+(t.src||t.href||t.tagName));
    }else{
      var loc=(e.filename?(' @ '+String(e.filename).split('/').pop()+':'+e.lineno+':'+e.colno):'');
      report((e.message||'\u811a\u672c\u9519\u8bef')+loc,e.filename||'',e.lineno||0);
    }
  }catch(x){}
},true);
window.addEventListener('unhandledrejection',function(e){
  try{var r=e.reason;show('Promise \u672a\u5904\u7406\u9519\u8bef: '+((r&&(r.stack||r.message))||r));}catch(x){}
});
var ce=console.error;
console.error=function(){
  try{var a=Array.prototype.slice.call(arguments).map(function(x){return (x&&(x.stack||x.message))||String(x);}).join(' ');if(a&&errs.indexOf(a)<0&&a.length<500)show(a.slice(0,300));}catch(x){}
  return ce.apply(console,arguments);
};
})();</script>"""

    /**
     * 3.7.193：WebView 的软件 Canvas（View.draw）抓不到 WebGL 帧缓冲；同时桌面 UA + 宽视口会让
     * 3D 页面把 canvas 放大到 2560×5634 级别，既吃内存又更容易在设备上黑屏。
     * 3.7.197：本地预览已改为响应式视口，页面宽度跟随窗口（小窗 210dp、整屏约 360-430dp），
     * devicePixelRatio 封顶到 2 既能让小窗画面清晰，又远小于旧桌面视口 2560×5634 的像素量；
     * 同时强制 preserveDrawingBuffer=true，供浏览器截图时通过 canvas.toDataURL 读取真实画面。
     */
    private val WEBGL_CAPTURE_HOOK = """<script>(function(){
if(window.__irisGlHook)return;window.__irisGlHook=true;
try{Object.defineProperty(window,'devicePixelRatio',{get:function(){return 2;},configurable:true});}catch(e){}
try{
  var get=HTMLCanvasElement.prototype.getContext;
  HTMLCanvasElement.prototype.getContext=function(type,attrs){
    try{
      var t=String(type||'').toLowerCase();
      if(t==='webgl'||t==='webgl2'||t==='experimental-webgl'){
        var o={};if(attrs)for(var k in attrs)o[k]=attrs[k];
        o.preserveDrawingBuffer=true;
        return get.call(this,type,o);
      }
    }catch(e){}
    return attrs===undefined?get.call(this,type):get.call(this,type,attrs);
  };
}catch(e){}
window.__irisCanvasShots=function(maxSide,quality){
  try{
    var out=[],cvs=document.querySelectorAll('canvas');
    var vw=window.innerWidth||1,vh=window.innerHeight||1;
    for(var i=0;i<cvs.length&&out.length<4;i++){
      var c=cvs[i];if(!c||c.width<=0||c.height<=0)continue;
      var r=c.getBoundingClientRect();
      if(r.width<8||r.height<8)continue;
      var st=getComputedStyle(c);
      if(st.display==='none'||st.visibility==='hidden'||parseFloat(st.opacity||'1')<0.05)continue;
      var sc=Math.min(1,(maxSide||1024)/Math.max(c.width,c.height));
      var w=Math.max(1,Math.round(c.width*sc)),h=Math.max(1,Math.round(c.height*sc));
      var t=document.createElement('canvas');t.width=w;t.height=h;
      var x=t.getContext('2d');if(!x)continue;
      x.fillStyle='#000';x.fillRect(0,0,w,h);x.drawImage(c,0,0,w,h);
      var data=t.toDataURL('image/jpeg',quality||0.84);
      var b=data.indexOf(',');if(b<0)continue;
      out.push({x:r.left/vw,y:r.top/vh,w:r.width/vw,h:r.height/vh,data:data.slice(b+1)});
    }
    return JSON.stringify(out);
  }catch(e){return '[]';}
};
})();</script>"""

    private fun isHtml(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in setOf("html", "htm", "xhtml")

    /**
     * 3.7.119: 本地预览也内置 Three.js：把 CDN 地址改写到 https://iridis.local/three/…（由
     * WebViewBrowser.shouldInterceptRequest 供给 assets），并在页面最早注入 import map，让
     * `import ... from 'three'` / `three/addons/...` 能正确解析；同时保留 3.7.116 的错误浮层。
     */
    internal fun hookHtml(bytes: ByteArray): ByteArray {
        val raw = String(bytes, Charsets.UTF_8)
        // 3.7.200：优先转成完全离线单文件（three/addons 用 data: URL 内联），和外部浏览器打开的是同一套运行方式；
        // 这样即使 WebView 无法访问外部 CDN、或自定义/私有工作区发生端口重映射，内置预览也能直接出画面。
        val offline = assetReader?.let { reader ->
            runCatching { ThreeAssets.standaloneOffline(raw, reader) }.getOrNull()
        }
        // standaloneOffline 已经把 importmap 合并并放到 <head>、删掉 TEST module、内联 three/addons，
        // 不再需要 prepare() 再补 iridis.local 映射（那样页面里仍会残留不可达的本地地址）。
        val (prepared0, mergedMap) = if (offline != null) offline to null else ThreeAssets.prepare(raw)
        // 3.7.197：本地预览统一用响应式 viewport；页面自带的 width=1280 等桌面 viewport 会覆盖注入，先移除。
        val prepared = Regex("<meta\\b[^>]*\\bname\\s*=\\s*[\"']?viewport[\"']?[^>]*>", RegexOption.IGNORE_CASE)
            .replace(prepared0, "")
        // 本地预览一律提供 three 映射：即使裸模块名写在外部 main.js 里（HTML 中没有 'three'），
        // import map 也会对该文档的所有 module 脚本生效。
        val mapTag = mergedMap ?: if (ThreeAssets.hasImportMap(prepared)) null else ThreeAssets.importMapTag()
        val glHook = if ("__irisGlHook" in prepared) "" else WEBGL_CAPTURE_HOOK
        val hook = if ("__irisErrHook" in prepared) "" else ERROR_HOOK
        val inject = RESPONSIVE_VIEWPORT + (mapTag ?: "") + glHook + hook
        val head = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE).find(prepared)
        val html = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE).find(prepared)
        val out = when {
            head != null -> prepared.substring(0, head.range.last + 1) + inject + prepared.substring(head.range.last + 1)
            html != null -> prepared.substring(0, html.range.last + 1) + "<head>" + inject + "</head>" + prepared.substring(html.range.last + 1)
            else -> {
                val doctype = Regex("^\\s*<!doctype\\b[^>]*>", RegexOption.IGNORE_CASE).find(prepared)
                if (doctype != null) prepared.substring(0, doctype.range.last + 1) + inject + prepared.substring(doctype.range.last + 1)
                else inject + prepared
            }
        }
        return out.toByteArray(Charsets.UTF_8)
    }

    private fun enc(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code) sb.append(c.toChar())
            else { sb.append('%'); sb.append("0123456789ABCDEF"[c ushr 4]); sb.append("0123456789ABCDEF"[c and 15]) }
        }
        return sb.toString()
    }
}