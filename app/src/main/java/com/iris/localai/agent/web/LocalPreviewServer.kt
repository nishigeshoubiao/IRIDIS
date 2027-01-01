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
    internal const val RESPONSIVE_VIEWPORT = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no\">"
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
     * 截图通过 canvas.toDataURL 读取真实画面（优先读 RAF 钩子缓存下来的每帧 2D 画面）。
     */
    private val WEBGL_CAPTURE_HOOK = """<script>(function(){
if(window.__irisGlHook)return;window.__irisGlHook=true;
try{Object.defineProperty(window,'devicePixelRatio',{get:function(){return 2;},configurable:true});}catch(e){}
// 3.7.222：不再改写 canvas.getContext 的 preserveDrawingBuffer（部分 Android WebView 上改上下文属性会黑屏）；
// 截图改用 RAF_FALLBACK_HOOK 在每帧 render 后抄下来的 2D 缓存，不需要保留 drawingBuffer。
window.__irisCanvasShots=function(maxSide,quality){
  try{
    var out=[],cvs=document.querySelectorAll('canvas');
    var vw=window.innerWidth||1,vh=window.innerHeight||1;
    for(var i=0;i<cvs.length&&out.length<4;i++){
      var c=cvs[i];if(!c||c.id==='__iris_mirror'||c.width<=0||c.height<=0)continue;
      var r=c.getBoundingClientRect();
      if(r.width<8||r.height<8)continue;
      var st=getComputedStyle(c);
      if(st.display==='none'||st.visibility==='hidden'||(parseFloat(st.opacity||'1')<0.05&&!c.__irisMirrored))continue;
      var sc=Math.min(1,(maxSide||1024)/Math.max(c.width,c.height));
      var w=Math.max(1,Math.round(c.width*sc)),h=Math.max(1,Math.round(c.height*sc));
      var t=document.createElement('canvas');t.width=w;t.height=h;
      var x=t.getContext('2d');if(!x)continue;
      var src=c,cc=(window.__irisShotCache&&window.__irisShotCache[i]);
      if(c.__irisMirrored){var mir=document.getElementById('__iris_mirror');if(mir&&mir.width>0)src=mir;}
      else if(cc&&cc.__irisStamp&&(Date.now()-cc.__irisStamp)<5000)src=cc;
      x.fillStyle='#000';x.fillRect(0,0,w,h);x.drawImage(src,0,0,w,h);
      var data=t.toDataURL('image/jpeg',quality||0.84);
      var b=data.indexOf(',');if(b<0)continue;
      var rx=r.left/vw,ry=r.top/vh,rw=r.width/vw,rh=r.height/vh;
      // 3.7.231：单张画布几乎铺满视口时直接按整屏贴回，避免坐标取整/窗口缩放导致画面只出现在左上角一小块。
      if(rw>0.92&&rh>0.92){rx=0;ry=0;rw=1;rh=1;}
      out.push({x:rx,y:ry,w:rw,h:rh,data:data.slice(b+1)});
    }
    return JSON.stringify(out);
  }catch(e){return '[]';}
};
})();</script>"""

    /**
     * 3.7.221：离屏 / 后台 WebView 会暂停原生 requestAnimationFrame，Three.js 页面的 animate() 连首帧都不执行，
     * 截图和 canvas.toDataURL 永远是黑的（模型因此误判「页面打不开/黑屏」）。这里给本地预览页的 rAF 加定时器兜底：
     * 原生 rAF 正常时用原生（60fps）；被 WebView 暂停时约 0.65 秒内由定时器接管绘制（隐藏时低频省电，挂回窗口后立刻恢复原生 60fps），保证首帧和截图画面始终存在。
     */
    private val RAF_FALLBACK_HOOK = """<script>(function(){
if(window.__irisRafHook)return;window.__irisRafHook=true;
var raf=window.requestAnimationFrame?window.requestAnimationFrame.bind(window):null;
var caf=window.cancelAnimationFrame?window.cancelAnimationFrame.bind(window):null;
var seq=1,ent={},shotCache=[],lastSnap=0;window.__irisFrames=0;window.__irisRafUsed=0;window.__irisShotCache=shotCache;
// 3.7.221：每帧绘制完成后把 WebGL canvas 抄到 2D 缓存（400ms 一次），
// 这样即使 WebView 不保留 drawingBuffer、toDataURL 读到黑帧，截图也能拿到真实画面。
var mirror=null,mctx=null,mStyle='',lastMirrorC=null,mRect=null,mLastW=0,mLastH=0,rectDirty=true,mScale=1,touchPts=0,touchUntil=0,touchCss=false;
addEventListener('resize',function(){rectDirty=true;});
addEventListener('scroll',function(){rectDirty=true;},true);
function touchDown(e){if(e.pointerType==='touch'){touchPts++;touchUntil=Date.now()+300;}}
function touchUp(e){if(e.pointerType==='touch'){touchPts=Math.max(0,touchPts-1);touchUntil=Date.now()+300;}}
window.addEventListener('pointerdown',touchDown,true);
window.addEventListener('pointerup',touchUp,true);
window.addEventListener('pointercancel',touchUp,true);
function isGlCanvas(c){
  if(c.__irisGl!==undefined)return c.__irisGl;
  try{c.__irisGl=!!(c.getContext('webgl2')||c.getContext('webgl')||c.getContext('experimental-webgl'));}catch(e){c.__irisGl=false;}
  return c.__irisGl;
}
function findGlCanvas(){
  try{
    if(lastMirrorC&&lastMirrorC.parentNode)return lastMirrorC;
    var cvs=document.querySelectorAll('canvas');
    for(var i=0;i<cvs.length;i++){var q=cvs[i];if(q.id!=='__iris_mirror'&&q.width>0&&q.height>0&&isGlCanvas(q))return q;}
  }catch(e){}
  return null;
}
function paintMirror(){
  // 3.7.227：每帧只做一次 drawImage（不再每 400ms 额外抄一份截图缓存，避免周期性卡顿）；
  // 画布位置每 600ms 或 resize 时刷新一次，避免每帧 getBoundingClientRect 引起布局抖动。
  try{
    var c=findGlCanvas();if(!c)return;
    if(rectDirty||!mRect||mLastW!==c.width||mLastH!==c.height){
      var r=c.getBoundingClientRect();if(r.width<8||r.height<8)return;
      mRect={l:r.left,t:r.top,w:r.width,h:r.height};mLastW=c.width;mLastH=c.height;rectDirty=false;
    }
    if(!mirror){
      mirror=document.createElement('canvas');mirror.id='__iris_mirror';
      mctx=mirror.getContext('2d',{alpha:false,desynchronized:true});if(!mctx)return;
    }
    // 3.7.228：触摸拖动/缩放期间先用 0.75 倍分辨率镜像（拷贝像素少 44%，更跟手），松手 300ms 后恢复全分辨率。
    var scale=(touchPts>0||Date.now()<touchUntil)?0.75:1;
    var mw=Math.max(1,Math.round(c.width*scale)),mh=Math.max(1,Math.round(c.height*scale));
    if(mirror.width!==mw||mirror.height!==mh){mirror.width=mw;mirror.height=mh;}
    mctx.drawImage(c,0,0,mw,mh);
    if(!touchCss){touchCss=true;try{document.documentElement.style.touchAction='none';if(document.body)document.body.style.touchAction='none';}catch(e){}}
    var css='position:fixed;left:'+mRect.l+'px;top:'+mRect.t+'px;width:'+mRect.w+'px;height:'+mRect.h+'px;pointer-events:none;display:block;opacity:1';
    if(css!==mStyle){mirror.style.cssText=css;mStyle=css;}
    var par=c.parentNode||document.body||document.documentElement;
    if(mirror.parentNode!==par||mirror.nextSibling!==c)par.insertBefore(mirror,c);
    if(lastMirrorC!==c){lastMirrorC=c;c.__irisMirrored=true;c.style.position='relative';}
  }catch(e){}
}
// 3.7.226：触摸兜底桥——如果 pointerdown 落到了 body/html/镜像层（没打到原始 WebGL canvas），
// 复制一份 PointerEvent 派发给 canvas，保证 OrbitControls 的拖动旋转/双指缩放仍能收到。
function forwardPointer(e){
  try{
    var c=findGlCanvas();if(!c)return;
    if(e.target===c)return;
    var t=e.target;
    if(!(t===document.body||t===document.documentElement||t===mirror))return;
    if(e.pointerType==='mouse'&&e.type==='pointerdown'&&e.button!==0)return;
    if(!c.__irisCapPatched){
      c.__irisCapPatched=true;
      try{c.setPointerCapture=function(){};c.releasePointerCapture=function(){};c.hasPointerCapture=function(){return false;};}catch(x){}
    }
    var ev=new PointerEvent(e.type,{pointerId:e.pointerId,pointerType:e.pointerType||'mouse',isPrimary:e.isPrimary===undefined?true:e.isPrimary,button:e.button,buttons:e.buttons,clientX:e.clientX,clientY:e.clientY,screenX:e.screenX,screenY:e.screenY,bubbles:true,cancelable:true,view:window});
    c.dispatchEvent(ev);
    if(e.pointerType!=='mouse'&&e.cancelable)e.preventDefault();
  }catch(x){}
}
window.addEventListener('pointerdown',forwardPointer,true);
window.addEventListener('pointermove',forwardPointer,true);
window.addEventListener('pointerup',forwardPointer,true);
window.addEventListener('pointercancel',forwardPointer,true);
function fire(id,e,t){
  if(!e||e.done)return; e.done=true;
  if(e.timer){clearTimeout(e.timer);e.timer=null;}
  if(e.nativeId&&caf){try{caf(e.nativeId);}catch(x){}}
  if(ent[id]===e)delete ent[id];
  window.__irisFrames=(window.__irisFrames||0)+1;
  try{e.cb(t);}catch(err){setTimeout(function(){throw err;},0);}
  paintMirror();
}
window.requestAnimationFrame=function(cb){
  if(typeof cb!=='function')return raf?raf(cb):0;
  window.__irisRafUsed=1;
  var id=seq++;
  var e={cb:cb,done:false,timer:null,nativeId:0};ent[id]=e;
  e.timer=setTimeout(function(){fire(id,e,performance.now());},650);
  if(raf){try{e.nativeId=raf(function(t){fire(id,e,t);});}catch(x){}}
  return id;
};
window.cancelAnimationFrame=function(id){
  var e=ent[id];if(e){e.done=true;if(e.timer){clearTimeout(e.timer);e.timer=null;}if(e.nativeId&&caf){try{caf(e.nativeId);}catch(x){}}delete ent[id];return;}
  if(caf){try{caf(id);}catch(x){}}
};
})();</script>"""


    /** 3.7.223：临时自检浮层——在内置浏览器页顶部显示 WebView WebGL/GPU/帧数/缓存画面状态，定位黑屏根因。 */
    private val DIAG_HOOK = """<script>(function(){
if(window.__irisDiagHook)return;window.__irisDiagHook=true;
function pxInfo(){
  var out=[];
  try{
    var c=document.querySelector('canvas');
    var ua=String(navigator.userAgent||'');
    var m=ua.match(/Chrome\/[0-9.]+/); var wv=ua.indexOf('; wv')>=0?'wv':'';
    out.push('UA '+(m?m[0]:'?')+' '+wv+' dpr='+(window.devicePixelRatio||1)+' '+innerWidth+'x'+innerHeight);
    var tc=document.createElement('canvas');var reason='';
    tc.addEventListener('webglcontextcreationerror',function(e){reason=e.statusMessage||'err';});
    var g2=tc.getContext('webgl2');var gl=g2||tc.getContext('webgl');
    var gi='null';
    if(gl){try{var ex=gl.getExtension('WEBGL_debug_renderer_info');gi='ok '+(ex?gl.getParameter(ex.UNMASKED_RENDERER_WEBGL):gl.getParameter(gl.RENDERER));}catch(e){gi='ok ?';}}
    else if(reason)gi='null('+reason+')';
    out.push('WebGL '+gi);
    out.push('canvas '+(c?c.width+'x'+c.height+' css '+Math.round(c.getBoundingClientRect().width)+'x'+Math.round(c.getBoundingClientRect().height)+' '+getComputedStyle(c).display+' op'+getComputedStyle(c).opacity:'none'));
    out.push('frames '+(window.__irisFrames||0)+' rafUsed '+(window.__irisRafUsed||0)+' rAF '+(typeof requestAnimationFrame));
    var nb='no-cache';
    try{var cc=window.__irisShotCache&&window.__irisShotCache[0];if(cc){var d=cc.getContext('2d').getImageData(0,0,cc.width,cc.height).data;var n=0,t=0;for(var y=0;y<cc.height;y+=Math.max(1,Math.floor(cc.height/36))){for(var x=0;x<cc.width;x+=Math.max(1,Math.floor(cc.width/24))){var i=(y*cc.width+x)*4;var r=d[i],g=d[i+1],b=d[i+2];if(Math.abs(r-11)+Math.abs(g-22)+Math.abs(b-38)>45)n++;t++;}}nb=n+'/'+t+' '+cc.width+'x'+cc.height;}}catch(e){nb='err '+e.message;}
    out.push('cache '+nb);
    var er=(window.__irisJsErrors||[]).slice(0,2).join(' | ');
    out.push('err '+(er?er.slice(0,150):'none'));
  }catch(e){out.push('diag err '+e.message);}
  return out.join('\n');
}
function draw(){
  try{
    var el=document.getElementById('__iris_diag');
    if(!el){el=document.createElement('div');el.id='__iris_diag';el.style.cssText='position:fixed;left:0;top:0;right:0;z-index:2147483646;background:rgba(0,0,0,.78);color:#9f9;font:11px/1.32 monospace;padding:4px 6px;white-space:pre-wrap;word-break:break-all;pointer-events:none;max-height:46%;overflow:hidden;text-align:left';}
    if(!el.parentNode){(document.body||document.documentElement).appendChild(el);}
    el.textContent=pxInfo();
  }catch(e){}
}
setInterval(draw,800);setTimeout(draw,300);setTimeout(draw,2000);
})();</script>"""

    private fun isHtml(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in setOf("html", "htm", "xhtml")

    /**
     * 3.7.119: 本地预览也内置 Three.js：把 CDN 地址改写到 https://iridis.local/three/…（由
     * WebViewBrowser.shouldInterceptRequest 供给 assets），并在页面最早注入 import map，让
     * `import ... from 'three'` / `three/addons/...` 能正确解析；同时保留 3.7.116 的错误浮层。
     */
    internal fun hookHtml(bytes: ByteArray): ByteArray {
        val raw0 = String(bytes, Charsets.UTF_8)
        // 3.7.228：内置预览里 OrbitControls 默认灵敏度偏低、双指缩放偏慢，统一把旋转/缩放速度调高一点（只影响内置预览）。
        val raw = raw0.replace(Regex("controls\\.enableDamping\\s*=\\s*true\\s*;")) {
            it.value + "\ncontrols.rotateSpeed = (controls.rotateSpeed || 1) * 1.8; controls.zoomSpeed = (controls.zoomSpeed || 1) * 1.25;"
        }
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
        val rafHook = if ("__irisRafHook" in prepared) "" else RAF_FALLBACK_HOOK
        val hook = if ("__irisErrHook" in prepared) "" else ERROR_HOOK
        // 3.7.225：自检完成，不再注入左上角自检浮层。
        val inject = RESPONSIVE_VIEWPORT + (mapTag ?: "") + rafHook + glHook + hook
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