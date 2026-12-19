package com.iris.localai.agent.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.iris.localai.agent.core.Args
import com.iris.localai.agent.core.Permission
import com.iris.localai.agent.vision.ImageOcrHolder
import com.iris.localai.agent.web.WebViewBrowser
import com.iris.localai.data.AttachmentKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * `image_search`：直接用用户这一轮发的图片做反向识图（上传图片本身，不是拿文字关键词去搜）。
 * 1) SauceNAO / trace.moe / ascii2d / IQDB：动漫/插画/画师；
 * 2) 百度识图（应用内真实 WebView 页面上传，国内可用）：电影/电视剧/明星/演员/人物/商品等；
 * 3) 本地 OCR 提取水印/字幕/UP主/作品名线索。
 */
object ImageSearchTool : SuspendTool {
    override val name = "image_search"
    override val label = "识图出处"
    override val description = "用用户刚发的图片直接反向搜图（SauceNAO/trace.moe/ascii2d/IQDB/百度识图），识别动漫/漫画/插画/画师、电影/电视剧/明星/演员/歌手/人物/商品/景点等各种类型"
    override val promptLine = "image_search(): reverse image search by uploading the user's attached photo — works for anime/manga/illustration/artist, movies/TV/celebrities/actors/singers/people, products/places and more (no args; optional index = 1..n)"
    override val risk = ToolRisk.NETWORK
    override val defaultPermission: Permission get() = Permission.ALLOW
    override val group = ToolGroup.OTHER

    private val ORIGIN_Q = Regex("(出处|来源|出自|哪部|哪一集|哪一话|什么动漫|啥动漫|什么动画|什么作品|哪个作品|什么电影|啥电影|什么剧|什么电视剧|什么综艺|哪部电影|哪部剧|谁演的|谁唱的|谁导的|什么歌|什么专辑|演员|明星|艺人|歌手|网红|名人|人物|这是谁|这是哪个|这是啥|这是什么|谁画的|画师|画手|绘师|插画师|插画|画作|原画|作者|pixiv|推特|同人|角色|这是什么动漫|这是什么动画|这是什么作品|这是什么电影|这是什么剧|这是什么角色|原图|图源|找同款|同款|什么牌子|什么牌子|品牌|什么商品|什么问题|什么型号|什么植物|什么动物|什么食物|什么建筑|什么景点|什么文物|什么作品|什么梗|梗图|表情包|壁纸|头像|识图|搜图|动漫|动画|番剧|galgame|漫画|游戏|影视|电影|电视剧)")

    /** 3.7.12: 只是要识别/提取/翻译图片上的文字（OCR），不是查图片出处。 */
    private val TEXT_TASK = Regex("(?i)(识别|提取|读出|读取|转写|抄写|认一下|认认).{0,10}(英文|中文|文字|文本|字|内容)|(图片|图里|图中|图上|上面|截图).{0,10}(英文|中文|文字|写的|写了什么|什么字)|(翻译|解释|念).{0,8}(图片|图里|图上|上面的|这段)|^(请|帮我|帮忙|麻烦)?\\s*(翻译|翻一下|翻译一下|翻译下|翻下|译一下|译下|翻译成|提取|提取文字|识别|识别文字|读一下|读下|转写|念一下|念下)(一下|下|文字|文本|内容|成中文|成英文|英文|中文)?[。.!！?？\\s]*$|(翻译|翻|译|读|念|提取|识别).{0,4}(一下|下|文字|文本|内容|成中文|成英文)|ocr|图片.{0,6}(文字|英文)|英文.{0,6}(识别|提取|翻译)")

    fun looksLikeTextTask(text: String): Boolean = TEXT_TASK.containsMatchIn(text)

    /** 3.7.6: 用户这句话是不是在问「图片出处 / 什么作品 / 谁画的」。3.7.12：识别/翻译图片文字优先按 OCR 处理。 */
    fun looksLikeOriginQuestion(text: String): Boolean = !looksLikeTextTask(text) && ORIGIN_Q.containsMatchIn(text)

    private const val UA_PC = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    /** 3.7.62: 用户明说是电影/明星/演员/歌手/真人 → 先查 360/百度通用识图；只有动漫/插画/画师问题才先查 SauceNAO/trace.moe/ascii2d/IQDB。 */
    private val STRONG_GENERAL_Q = Regex("明星|演员|歌手|艺人|网红|名人|真人|电影|电视剧|综艺|剧照|影视|主演|谁演的|真人版|歌手|偶像")
    private val ANIME_Q = Regex("动漫|动画|动画片|番剧|什么番|漫画|插画|画师|画手|绘师|原画|同人|galgame|二次元|哪一话|哪一集|角色|声优|配音|立绘|cg|壁纸|头像|pixiv|画作|谁画的|谁画")
    fun generalFirst(text: String): Boolean {
        val q = text.lowercase()
        if (STRONG_GENERAL_Q.containsMatchIn(q)) return true
        return !ANIME_Q.containsMatchIn(q)
    }

    override suspend fun runSuspend(args: JsonObject, env: ToolEnv, progress: (String) -> Unit): ToolResult = withContext(Dispatchers.IO) {
        val imgs = env.attachments.filter { it.kind == AttachmentKind.IMAGE && File(it.path).isFile }
        if (imgs.isEmpty()) return@withContext ToolResult(false, "Error: 本轮消息没有图片附件。请用户先上传图片，再让我识别出处。", "没有图片")
        val idx = (Args.int(args, "index", "n", "id") ?: 1).coerceIn(1, imgs.size)
        val file = File(imgs[idx - 1].path)
        val raw = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            ?: return@withContext ToolResult(false, "Error: 图片读取失败：${file.name}", "图片读取失败")
        val box = contentBox(raw)
        val bytes = encodeRegion(raw, box[0], box[1], box[2], box[3])
        if (bytes == null) { raw.recycle(); return@withContext ToolResult(false, "Error: 图片编码失败", "图片编码失败") }
        val notes = ArrayList<String>()
        val preferGeneral = generalFirst(env.userText)
        // 3.7.40: 先做本地离线 OCR：水印/字幕/UP主/海报文字（如「荣梓杉」「大会员」「疯狂动物城」）是影视/明星/画师识别的关键线索
        val ocrText = runCatching { ImageOcrHolder.impl?.recognize(file.absolutePath) }.getOrNull().orEmpty().trim()
        fun withOcr(text: String): String = if (ocrText.isBlank()) text else text +
            "\n\n【图片文字 OCR（本地）】\n" + ocrText.take(700) +
            "\n提示：若 OCR 文字中出现人名/演员/UP主/作品名/画师名/水印，请把它当作高价值候选关键词，用内置 web_search（不要用报错的 MCP）搜索『关键词 + 演员/电影/动漫/画师』核实。"

        var sauce: Pair<Double, String>? = null
        var best: Pair<Double, String>? = null
        val creativeNotes = ArrayList<String>()
        val generalNotes = ArrayList<String>()
        var so360Err: String? = null
        var baiduErr: String? = null
        var so360Used = false
        var baiduUsed = false

        val phases = if (preferGeneral) listOf("general", "creative") else listOf("creative", "general")
        for (phase in phases) {
            if (phase == "general") {
                // 2) 通用反向识图：电影、电视剧、明星、演员、歌手、人物、商品、景点等。
                // 3.7.43: 360 识图改成纯 HTTP 表单反查（st.so.com 的 upload + stu 接口），不依赖 WebView，
                // 先跑它保证「一定有结果」；百度识图再用真实页面补一轮（失败也不再拖垮整次识图）。
                progress("正在用360识图反查（国内直连）…")
                val so360 = runCatching { so360Http(bytes) }.getOrElse { e ->
                    so360Err = (e.message ?: e.javaClass.simpleName).take(120); null
                }
                if (!so360.isNullOrBlank()) { generalNotes += so360.trim(); so360Used = true }
                // 3.7.46: 360 HTTP 反查失败时，再试一次应用内真实 WebView 页面（st.so.com 上传→结果页）。
                if (!so360Used) {
                    val wv360 = runCatching {
                        (env.browser as? WebViewBrowser)?.reverseImageSearch360(bytes, { msg -> progress(msg) })
                    }.getOrNull()
                    if (!wv360.isNullOrBlank()) { generalNotes += wv360.trim(); so360Used = true }
                }
                if (!so360Used) notes += "360识图无结果/不可达" + (so360Err?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: "")

                progress("正在用应用内浏览器打开百度识图反查…")
                val baiduWeb = runCatching {
                    (env.browser as? WebViewBrowser)?.reverseImageSearchBaidu(bytes, { msg -> progress(msg) }, 30_000)
                }.getOrElse { e -> baiduErr = (e.message ?: e.javaClass.simpleName).take(120); null }
                if (!baiduWeb.isNullOrBlank()) { generalNotes += baiduWeb.trim(); baiduUsed = true }
                else if (!so360Used) notes += "百度识图：应用内页面未返回结果（可能被风控）" + (baiduErr?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: "")
                runCatching {
                    android.util.Log.i("IrisAgent", "image_search general: 360=$so360Used err=$so360Err baidu=$baiduUsed err=$baiduErr")
                }
            } else {
                // 通用识图已经拿到结果就不再跑动漫/插画库，免得明星/电影图等几十秒还先出动漫候选。
                if (preferGeneral && (so360Used || baiduUsed)) continue
                // 0) SauceNAO（动漫/插画/同人图库，按图片本身检索）：对 JPEG 压缩和几像素裁切差异稳健。
                progress("正在用图片匹配 SauceNAO 图库…")
                val sauceRes = runCatching { sauceNao(bytes) }.getOrNull()
                sauce = sauceRes
                if (sauceRes != null && sauceRes.first >= 0.85) {
                    if (!raw.isRecycled) raw.recycle()
                    return@withContext ToolResult(true, capTokens(withOcr(sauceRes.second), env.outputTokens * 3), "SauceNAO 识别完成")
                }
                if (sauceRes != null) notes += "SauceNAO 置信度不足(${(sauceRes.first * 100).toInt()}%)"

                // 1) trace.moe：动漫截图出处（SauceNAO 没把握时的第二引擎）。
                // 先传裁掉黑边的整帧；相似度不够再用几个取景框重试（黑边/构图偏移会让相似度从 0.8 掉到 0.5）
                progress("正在用图片匹配动漫帧库…")
                var bestRes = runCatching { traceMoe(bytes) }.getOrNull()
                if (bestRes == null || bestRes.first < 0.80) {
                    val W = box[2] - box[0]; val H = box[3] - box[1]
                    for (frac in listOf(0.86f, 0.80f)) {
                        val ww = (W * frac).toInt()
                        val starts = listOf((box[0] + W * 0.035f).toInt(), box[0] + (W - ww) / 2, box[2] - ww)
                        for (sx in starts) {
                            if (bestRes != null && bestRes.first >= 0.80) break
                            val b2 = encodeRegion(raw, sx, box[1], sx + ww, box[3]) ?: continue
                            delay(1100) // trace.moe 限速：约 1 次/秒
                            val r = runCatching { traceMoe(b2) }.getOrNull() ?: continue
                            if (bestRes == null || r.first > bestRes.first) bestRes = r
                        }
                        if (bestRes != null && bestRes.first >= 0.70) break
                    }
                }
                best = bestRes
                if (bestRes != null && bestRes.second != null && bestRes.first >= 0.80) {
                    if (!raw.isRecycled) raw.recycle()
                    return@withContext ToolResult(true, capTokens(withOcr(bestRes.second!!), env.outputTokens * 3), "trace.moe 识别完成")
                }

                // 1b) ascii2d / IQDB：插画/漫画/同人图/画师溯源（尤其适合找画手、原图、Pixiv/Twitter 出处）。
                progress("正在匹配 ascii2d / IQDB 插画图库…")
                val ascii = runCatching { ascii2d(bytes) }.getOrNull()
                val iqdb = runCatching { iqdb(bytes) }.getOrNull()
                if (ascii != null && ascii.isNotBlank()) creativeNotes += ascii
                if (iqdb != null && iqdb.isNotBlank()) creativeNotes += iqdb
                if (sauceRes != null) creativeNotes.add(0, sauceRes.second)
                if (bestRes != null && bestRes.second != null) creativeNotes += bestRes.second!!
            }
        }
        if (!raw.isRecycled) raw.recycle()

        if (creativeNotes.isNotEmpty() || generalNotes.isNotEmpty()) {
            val out = StringBuilder()
            // 3.7.46: 通用反向识图（电影/明星/人物/商品，正是用户问“这是什么/这是谁”时要的）放最前面，
            // 插画图库（SauceNAO/ascii2d/IQDB）放后面；每段限长，避免小上下文模型（4096）截断/忽略真正的结果。
            if (generalNotes.isNotEmpty()) {
                out.append("═══ 通用反向识图线索（电影·电视剧·明星·演员·歌手·人物·商品·景点等）═══\n")
                generalNotes.forEach { out.append(it.trim().take(1500)).append("\n\n") }
            }
            if (creativeNotes.isNotEmpty()) {
                out.append("═══ 作品 / 角色 / 画师线索（动漫·插画·同人图库）═══\n")
                creativeNotes.forEach { out.append(it.trim().take(1000)).append("\n\n") }
            }
            if (ocrText.isNotBlank()) {
                out.append("【图片文字 OCR（本地）】\n").append(ocrText.take(400)).append("\n\n")
            }
            if (generalNotes.isEmpty() && notes.isNotEmpty()) {
                out.append("识图引擎状态：").append(notes.joinToString("；")).append("\n")
            }
            out.append("提示：不同引擎结果可能冲突；请优先采用高相似度/高置信度结果，并将低置信度内容明确标为候选。若候选或 OCR 里出现作品名/人物名/演员/UP主/画师名，或画面描述仍不明确，请用内置 web_search 搜「候选名/关键词 + 演员/电影/动漫/画师」交叉核实（例如「白敬亭 边程 演员 对比」），不要重复搜「这是哪个明星」这种原问题；搜一次仍不确定就如实列出候选并说明无法确认，不要只凭画面猜。")
            val summary = when {
                (best != null && best!!.first >= 0.70) || (sauce != null && sauce!!.first >= 0.70) -> "识图完成（多引擎）"
                baiduUsed && so360Used -> "反向识图完成（360+百度）"
                so360Used -> "反向识图完成（360识图）"
                baiduUsed -> "反向识图完成（百度识图）"
                else -> "插画图库候选（低置信度）"
            }
            return@withContext ToolResult(true, capTokens(out.toString(), minOf(env.outputTokens * 4, 2600)), summary)
        }
        ToolResult(false, "Error: 反向识图失败（${notes.joinToString("，")}）。不是图片的问题：当前识图引擎均不可达/未匹配；可稍后重试，或改用 web_search 按画面线索搜索（结论只能标为推测）。", "识图失败")
    }

    // ---------------------------------------------------------------- 360 识图（纯 HTTP）

    /**
     * 3.7.43: 360 识图（st.so.com）纯 HTTP 反查——和网页完全同一条链路：
     * GET 首页拿 Cookie → POST /r 上传图片（form: img_buf=data:image/jpeg;base64,…）→
     * 从返回 HTML 取上传后的图片地址 → POST /stu?a=mrecomm 拿相似图片标题、a=dqrecomm 拿识别标签。
     * 不依赖 WebView，国内直连，通常 3~8 秒返回；失败返回 null。
     */
    private fun so360Http(bytes: ByteArray): String? {
        val cookies = LinkedHashMap<String, String>()
        fun cookieHeader() = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        fun absorb(c: HttpURLConnection) {
            val lines = c.headerFields.entries.firstOrNull { it.key.equals("Set-Cookie", true) }?.value ?: return
            for (line in lines) {
                val kv = line.substringBefore(';')
                val i = kv.indexOf('=')
                if (i > 0) cookies[kv.substring(0, i).trim()] = kv.substring(i + 1).trim()
            }
        }
        fun call(url: String, method: String, body: ByteArray?, referer: String?): String {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 15_000
                c.readTimeout = 35_000
                c.instanceFollowRedirects = true
                c.requestMethod = method
                c.setRequestProperty("User-Agent", UA_PC)
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
                c.setRequestProperty("Accept", if (method == "GET") "text/html,application/xhtml+xml,*/*" else "*/*")
                if (referer != null) c.setRequestProperty("Referer", referer)
                val ck = cookieHeader()
                if (ck.isNotEmpty()) c.setRequestProperty("Cookie", ck)
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    c.setFixedLengthStreamingMode(body.size)
                    c.outputStream.use { it.write(body) }
                }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                absorb(c)
                if (code !in 200..299) error("HTTP $code")
                return text
            } finally {
                c.disconnect()
            }
        }
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
        fun jsonp(text: String): JSONObject? = runCatching {
            JSONObject(text.substringAfter('(', "").substringBeforeLast(')'))
        }.getOrNull()

        // 首页拿 Cookie 失败不致命（后面仍带现有 Cookie/无 Cookie 继续）。
        runCatching { call("https://st.so.com/", "GET", null, null) }
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        val upload = ("upload=image.jpg&img_url=&img_buf=" + enc("data:image/jpeg;base64," + b64) +
            "&submittype=upload&src=st").toByteArray(Charsets.UTF_8)
        val htmlRaw = call("https://st.so.com/r?src=st&srcsp=home", "POST", upload, "https://st.so.com/")
        // 3.7.46: 兼容 JSON 里被转义的 URL（https:\/\/p1.so.qhimg.com\/...）和协议相对地址（//p1...）。
        val html = htmlRaw.replace("\\/", "/")
        val mImg = Regex("(?:https?:)?//p\\d\\.so\\.qhimg\\.com/[A-Za-z0-9_\\-./]+\\.(?:jpg|jpeg|png|webp)")
            .find(html)
        val imgUrl = mImg?.value?.let { if (it.startsWith("//")) "https:$it" else it } ?: return null
        val stuBody = ("img_url=" + enc(imgUrl)).toByteArray(Charsets.UTF_8)
        val m = jsonp(call("https://st.so.com/stu?a=mrecomm&start=0&callback=cb", "POST", stuBody, "https://st.so.com/r?src=st&srcsp=home"))
        val d = jsonp(call("https://st.so.com/stu?a=dqrecomm&callback=cb", "POST", stuBody, "https://st.so.com/r?src=st&srcsp=home"))

        val out = StringBuilder("【360识图】\n")
        Regex("图片尺寸：(\\d+\\s*[x×]\\s*\\d+)").find(html)?.groupValues?.get(1)?.let {
            out.append("图片尺寸：").append(it).append("\n")
        }
        val tags = ArrayList<String>()
        d?.optJSONObject("data")?.optJSONArray("result")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { tags += it }
        }
        if (tags.isNotEmpty()) out.append("识别标签：").append(tags.distinct().take(12).joinToString("、")).append("\n")
        val arr = m?.optJSONObject("data")?.optJSONArray("result")
        var added = 0
        val seen = HashSet<String>()
        if (arr != null) for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title").trim().ifBlank { o.optString("content").trim() }.replace(Regex("\\s+"), " ").take(70)
            if (title.isBlank() || !seen.add(title.take(30))) continue
            out.append(++added).append(". ").append(title)
            val purl = o.optString("purl").trim()
            if (purl.startsWith("http")) out.append(" — ").append(purl.take(70))
            out.append("\n")
            if (added >= 8) break
        }
        if (added == 0 && tags.isEmpty()) return null
        out.append("（以上为360识图相似图标题/识别标签，仅供参考；OCR 里的名字更可靠）")
        return out.toString().trim()
    }

    // ---------------------------------------------------------------- 图片预处理

    /** 图片内容区（去掉纯黑/近黑边），返回 [left, top, right, bottom]（right/bottom 为闭区间）。 */
    private fun contentBox(src: Bitmap): IntArray {
        val w = src.width; val h = src.height
        val full = intArrayOf(0, 0, w - 1, h - 1)
        if (w < 64 || h < 64) return full
        fun lum(c: Int): Int = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
        val STEPS = 60
        fun colMean(x: Int): Int {
            var s = 0; var n = 0; var y = 0
            val step = (h / STEPS).coerceAtLeast(1)
            while (y < h) { s += lum(src.getPixel(x, y)); n++; y += step }
            return s / n
        }
        fun rowMean(y: Int, l: Int, r: Int): Int {
            var s = 0; var n = 0; var x = l
            val step = ((r - l + 1) / STEPS).coerceAtLeast(1)
            while (x <= r) { s += lum(src.getPixel(x, y)); n++; x += step }
            return s / n
        }
        // 列平均亮度数组（只算一次），黑边列亮度接近 0
        val col = IntArray(w) { colMean(it) }
        val sorted = col.sorted(); val med = sorted[sorted.size / 2]
        if (med < 24) return full          // 整张图偏黑（夜景/深色界面），不裁
        val thr = (med * 0.30f).toInt().coerceAtLeast(14)
        var left = 0; while (left < w && col[left] < thr) left++
        var right = w - 1; while (right > left && col[right] < thr) right--
        if (left >= right) return full
        val rw = right - left + 1
        // 行平均亮度（在内容列范围内）
        val row = IntArray(h) { rowMean(it, left, right) }
        val srow = row.sorted(); val medR = srow[srow.size / 2]
        if (medR < 24) return full
        val thrR = (medR * 0.30f).toInt().coerceAtLeast(14)
        var top = 0; while (top < h && row[top] < thrR) top++
        var bottom = h - 1; while (bottom > top && row[bottom] < thrR) bottom--
        if (top >= bottom) return full
        val ch = bottom - top + 1
        // 只有裁掉至少 4% 面积才值得，避免误裁暗部
        if (rw.toLong() * ch > w.toLong() * h * 96 / 100) return full
        return intArrayOf(left, top, right, bottom)
    }

    /** 把原图指定区域缩放（长边≤1280）并压成 JPEG。 */
    private fun encodeRegion(src: Bitmap, l: Int, t: Int, r: Int, b: Int): ByteArray? = runCatching {
        val cw = (r - l + 1).coerceIn(1, src.width - l)
        val ch = (b - t + 1).coerceIn(1, src.height - t)
        val region = if (l == 0 && t == 0 && cw == src.width && ch == src.height) src else Bitmap.createBitmap(src, l, t, cw, ch)
        val maxSide = 1280
        val long = maxOf(region.width, region.height)
        val bmp = if (long > maxSide) {
            val s = maxSide.toFloat() / long
            Bitmap.createScaledBitmap(region, (region.width * s).toInt().coerceAtLeast(1), (region.height * s).toInt().coerceAtLeast(1), true)
        } else region
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, bos)
        if (bmp !== region) bmp.recycle()
        if (region !== src) region.recycle()
        bos.toByteArray()
    }.getOrNull()

    private fun multipart(url: String, field: String, fileBytes: ByteArray, filename: String, headers: Map<String, String>, timeoutMs: Int): HttpURLConnection =
        multipartMulti(url, emptyList(), field, fileBytes, filename, headers, timeoutMs)

    private fun multipartMulti(url: String, fields: List<Pair<String, String>>, fileField: String, fileBytes: ByteArray, filename: String, headers: Map<String, String>, timeoutMs: Int): HttpURLConnection {
        val boundary = "----IrisBoundary" + System.currentTimeMillis()
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.instanceFollowRedirects = false
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.doOutput = true
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        val sb = StringBuilder()
        for ((k, v) in fields) sb.append("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
        sb.append("--$boundary\r\nContent-Disposition: form-data; name=\"$fileField\"; filename=\"$filename\"\r\nContent-Type: image/jpeg\r\n\r\n")
        val head = sb.toString().toByteArray()
        val tail = "\r\n--$boundary--\r\n".toByteArray()
        conn.setFixedLengthStreamingMode(head.size + fileBytes.size + tail.size)
        conn.outputStream.use { it.write(head); it.write(fileBytes); it.write(tail) }
        return conn
    }

    private fun readAll(c: HttpURLConnection): String = runCatching {
        (c.inputStream ?: c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
    }.getOrDefault("")

    // ---------------------------------------------------------------- SauceNAO（动漫/插画图库，以图搜图）

    /** 返回 (相似度, 格式化结果)；无结果返回 null。用网页上传接口（无需 API key），对裁边/压缩差异比 trace.moe 稳。 */
    private fun sauceNao(img: ByteArray): Pair<Double, String>? {
        val c = multipartMulti(
            "https://saucenao.com/search.php",
            listOf("db" to "999", "numres" to "5"),
            "file", img, "image.jpg",
            mapOf(
                "User-Agent" to UA_PC,
                "Accept" to "text/html,application/xhtml+xml",
                "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
                "Referer" to "https://saucenao.com/",
            ), 20_000,
        )
        if (c.responseCode !in 200..299) return null
        val html = readAll(c)
        if (html.isBlank()) return null
        val blocks = html.split("class=\"resulttable\"").drop(1)
        data class Row(val sim: Double, val line: String, val extra: String, val link: String)
        val rows = ArrayList<Row>()
        for (b in blocks.take(6)) {
            val sim = Regex("class=\"resultsimilarityinfo\">\\s*([0-9.]+)%").find(b)?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
            val titleHtml = Regex("class=\"resulttitle\">(.*?)</div>", RegexOption.DOT_MATCHES_ALL).find(b)?.groupValues?.get(1).orEmpty()
            val title = cleanHtml(titleHtml)
            if (title.isBlank()) continue
            val colHtml = Regex("class=\"resultcontentcolumn\">(.*?)</div>", RegexOption.DOT_MATCHES_ALL).find(b)?.groupValues?.get(1).orEmpty()
            val extra = cleanHtml(colHtml).take(260)
            val link = Regex("href=\"(https?://[^\"]+)\"").findAll(b).map { it.groupValues[1] }
                .firstOrNull { !it.contains("saucenao.com") && !it.contains("img3.saucenao") && !it.endsWith(".ico") }.orEmpty()
            rows += Row(sim / 100.0, title, extra, link)
        }
        val best = rows.maxByOrNull { it.sim } ?: return null
        val out = StringBuilder()
        out.append("【SauceNAO 以图搜图 · 直接用图片匹配】\n")
        if (best.sim >= 0.70) {
            out.append("最匹配：${best.line}（相似度 ${(best.sim * 100).toInt()}%）\n")
        } else {
            out.append("注意：最高相似度只有 ${(best.sim * 100).toInt()}%，可能不可靠，请结合画面/其他线索判断，不要直接当成确定出处。\n")
            out.append("最接近的候选：${best.line}\n")
        }
        if (best.extra.isNotBlank()) out.append("附加信息：${best.extra}\n")
        val creator = Regex("(?i)(?:Creator|Artist|Author|Member|Uploader)\\s*[:：]\\s*([^;\\n|]+)").find(best.extra)?.groupValues?.get(1)?.trim()
        if (!creator.isNullOrBlank()) out.append("画师/作者线索：$creator\n")
        // 3.7.7: 模型的机器翻译常把外文名生硬直译错（如 Chuunibyou demo Koi ga Shitai → 「中二病即使带恋爱」），
        // 用豆瓣联想补一个通用中文译名，模型直接采用即可
        val jpTitle = Regex("JP Title:\\s*(.*?)(?=\\s+EP Name:|\\s+Est Time:|$)").find(best.extra)?.groupValues?.get(1)?.trim().orEmpty()
        val cnTitle = runCatching { doubanTitle(jpTitle.ifBlank { best.line }) }.getOrNull()
            ?: runCatching { if (jpTitle.isNotBlank()) doubanTitle(best.line) else null }.getOrNull()
        if (!cnTitle.isNullOrBlank()) out.append("中文通用名（豆瓣）：$cnTitle\n")
        out.append("注意：回答中文作品名时优先使用上面的「中文通用名」，没有时保留原文并说明常见译名，不要自己逐词直译外文名。\n")
        if (best.link.startsWith("http")) out.append("来源页：${best.link}\n")
        val floor = if (best.sim >= 0.70) 0.65 else 0.55
        val others = rows.filter { it.line != best.line && it.sim >= floor }.distinctBy { it.line }.take(4)
        if (others.isNotEmpty()) {
            out.append("其他候选：\n")
            others.forEachIndexed { i, r -> out.append("${i + 1}. ${r.line}（${(r.sim * 100).toInt()}%）\n") }
        }
        return best.sim to out.toString().trim()
    }

    private fun cleanHtml(s: String): String = unescapeHtml(s.replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim()

    private val cnTitleCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 用豆瓣搜索联想把日文/原标题换成通用中文译名（失败返回 null，不影响识图结果）。 */
    private fun doubanTitle(query: String): String? {
        val q = query.trim().take(80)
        if (q.isEmpty()) return null
        cnTitleCache[q]?.let { return it.ifBlank { null } }
        val url = "https://www.douban.com/j/search_suggest?q=" + URLEncoder.encode(q, "UTF-8")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 4000
        c.setRequestProperty("User-Agent", UA_PC)
        c.setRequestProperty("Referer", "https://www.douban.com/")
        c.setRequestProperty("Accept", "application/json, text/javascript, */*")
        var ans: String? = null
        try {
            if (c.responseCode in 200..299) {
                val j = runCatching { JSONObject(readAll(c)) }.getOrNull()
                val cards = j?.optJSONArray("cards")
                if (cards != null) {
                    var fallback: String? = null
                    for (i in 0 until minOf(cards.length(), 8)) {
                        val card = cards.optJSONObject(i) ?: continue
                        val type = card.optString("type")
                        val title = card.optString("title").trim()
                        if (title.isEmpty() || title.startsWith("『")) continue
                        if (type != "movie" && type != "tv") continue
                        val sub = card.optString("card_subtitle")
                        if (fallback == null) fallback = title
                        if (sub.contains("动画") || sub.contains("日本")) { ans = title; break }
                    }
                    if (ans == null) ans = fallback
                }
            }
        } finally { runCatching { c.disconnect() } }
        cnTitleCache[q] = ans.orEmpty()
        return ans
    }

    // ---------------------------------------------------------------- trace.moe（动漫截图出处）

    /** 返回 (相似度, 格式化结果)；无结果返回 null。 */
    private fun traceMoe(img: ByteArray): Pair<Double, String>? {
        // 注意：不要带 cutBorders 参数！trace.moe 的自动裁边会把已经裁过黑边的图再裁一次，相似度会从 0.81 掉到 0.45
        val c = multipart("https://api.trace.moe/search?anilistInfo", "image", img, "image.jpg", mapOf(
            "User-Agent" to "IRIDIS/3.7", "Accept" to "application/json",
        ), 20_000)
        if (c.responseCode !in 200..299) return null
        val j = runCatching { JSONObject(readAll(c)) }.getOrNull() ?: return null
        val arr = j.optJSONArray("result") ?: return null
        if (arr.length() == 0) return null
        data class Row(val sim: Double, val line: String, val preview: String)
        val rows = ArrayList<Row>()
        for (i in 0 until minOf(arr.length(), 5)) {
            val r = arr.optJSONObject(i) ?: continue
            val sim = r.optDouble("similarity", 0.0)
            val a = r.optJSONObject("anilist")
            val t = a?.optJSONObject("title")
            val title = sequenceOf("chinese", "native", "romaji", "english").mapNotNull { t?.optString(it)?.takeIf { s -> s.isNotBlank() } }.firstOrNull()
                ?: "未知作品"
            val ep = if (r.isNull("episode")) null else r.optInt("episode")
            val from = r.optDouble("from", -1.0)
            val ts = if (from >= 0) "%02d:%02d".format((from / 60).toInt(), (from % 60).toInt()) else "?"
            val fmt = a?.optString("format").orEmpty()
            val sb = StringBuilder(title)
            if (ep != null && ep > 0) sb.append(" 第${ep}集") else if (fmt == "MOVIE") sb.append("（剧场版）") else if (fmt == "OVA" || fmt == "OAD") sb.append("（OVA）")
            sb.append(" @ ").append(ts)
            a?.optString("siteUrl")?.takeIf { it.startsWith("http") }?.let { sb.append("  ").append(it) }
            rows += Row(sim, sb.toString(), r.optString("image"))
        }
        val best = rows.maxByOrNull { it.sim } ?: return null
        val out = StringBuilder()
        out.append("【trace.moe 动漫截图出处识别 · 直接用图片匹配】\n")
        if (best.sim >= 0.70) {
            out.append("最匹配：${best.line}（相似度 ${(best.sim * 100).toInt()}%）\n")
        } else {
            out.append("注意：最高相似度只有 ${(best.sim * 100).toInt()}%，可能不可靠，请结合画面/其他线索判断，不要直接当成确定出处。\n")
            out.append("最接近的候选：${best.line}\n")
        }
        if (best.preview.startsWith("http")) out.append("匹配到的原画面帧：${best.preview}\n")
        val floor = if (best.sim >= 0.70) 0.70 else 0.45
        val others = rows.filter { it !== best && it.sim >= floor }.distinctBy { it.line.substringBefore(" @") }.take(4)
        if (others.isNotEmpty()) {
            out.append("其他候选：\n")
            others.forEachIndexed { i, r -> out.append("${i + 1}. ${r.line}（${(r.sim * 100).toInt()}%）\n") }
        }
        return best.sim to out.toString().trim()
    }

    // ---------------------------------------------------------------- ascii2d（插画/画师/原图溯源）

    private fun ascii2d(img: ByteArray): String? {
        val post = multipart("https://ascii2d.net/search/file", "file", img, "image.jpg", mapOf(
            "User-Agent" to UA_PC,
            "Origin" to "https://ascii2d.net",
            "Referer" to "https://ascii2d.net/",
            "Accept" to "text/html,application/xhtml+xml",
        ), 15_000)
        val code = post.responseCode
        if (code !in 200..399) return null
        val loc = post.getHeaderField("Location")
        val html0 = if (code in 200..299) readAll(post) else ""
        val target = when {
            !loc.isNullOrBlank() -> if (loc.startsWith("http")) loc else "https://ascii2d.net$loc"
            html0.contains("/search/") -> Regex("(?:href|url)=[\"']([^\"']*/search/[^\"']+)[\"']").find(html0)?.let {
                val u = it.groupValues[1]; if (u.startsWith("http")) u else "https://ascii2d.net$u"
            }
            else -> null
        } ?: return null
        val html = if (html0.isNotBlank() && html0.contains("item-box")) html0 else runCatching { getText(target, UA_PC, 15_000) }.getOrNull().orEmpty()
        if (html.isBlank()) return null
        data class Row(val title: String, val detail: String, val thumb: String)
        val rows = ArrayList<Row>()
        // 每条结果：<div class="item-box">…<h6><a href="/details/…">标题</a></h6>…
        val boxes = html.split("class=\"item-box\"").drop(1)
        for (b in boxes.take(8)) {
            val d = Regex("href=\"(/details/[^\"]+)\"|href=\"(https://ascii2d\\.net/details/[^\"]+)\"").find(b)
            val detailPath = d?.groupValues?.let { g -> if (g[1].isNotBlank()) g[1] else g[2] }.orEmpty()
            val titleHtml = Regex("<h6[^>]*>([\\s\\S]*?)</h6>").find(b)?.groupValues?.get(1).orEmpty()
            val title = cleanHtml(titleHtml).ifBlank { "ascii2d 匹配结果" }
            val detail = if (detailPath.startsWith("http")) detailPath else if (detailPath.isNotBlank()) "https://ascii2d.net$detailPath" else ""
            if (detail.isNotBlank() || title.isNotBlank()) rows += Row(title, detail, "")
        }
        if (rows.isEmpty()) {
            Regex("href=\"((?:https://ascii2d\\.net)?/details/[^\"]+)\"[^>]*>([^<]{2,120})<").findAll(html).forEach { m ->
                val u = m.groupValues[1]; val title = unescapeHtml(m.groupValues[2]).trim()
                if (title.isNotBlank() && rows.none { it.detail.endsWith(u) }) rows += Row(title, if (u.startsWith("http")) u else "https://ascii2d.net$u", "")
            }
        }
        if (rows.isEmpty()) return null
        val out = StringBuilder("【ascii2d 插画/画师溯源 · 直接用图片匹配】\n")
        out.append("匹配结果页：").append(target).append("\n")
        rows.take(3).forEachIndexed { i, r ->
            out.append("${i + 1}. ${r.title}\n")
            if (r.detail.isNotBlank()) {
                out.append("   详情页：${r.detail}\n")
                // 详情页里有原图/作者/Pixiv/Twitter 线索，取第一条拉取
                if (i == 0) {
                    val dh = runCatching { getText(r.detail, UA_PC, 10_000) }.getOrNull().orEmpty()
                    val links = Regex("href=\"(https?://[^\"]+)\"[^>]*>([^<]{0,80})<").findAll(dh)
                        .map { it.groupValues[1] to cleanHtml(it.groupValues[2]) }
                        .filter { (u, _) -> u.contains("pixiv.") || u.contains("twitter.com") || u.contains("x.com") || u.contains("danbooru") || u.contains("yande.re") || u.contains("artstation") || u.contains("deviantart") }
                        .distinctBy { it.first }.take(4).toList()
                    if (links.isNotEmpty()) out.append("   画师/原图线索：").append(links.joinToString("；") { (u, t) -> if (t.isBlank()) u else "$t — $u" }).append("\n")
                }
            }
        }
        out.append("注意：ascii2d 不显示百分比相似度，优先按 1–3 条候选的标题/画师链接判断；不要让模型只看第一条就下结论。")
        return out.toString().trim()
    }

    // ---------------------------------------------------------------- IQDB（插画/动画图库）

    private fun iqdb(img: ByteArray): String? {
        val c = multipart("https://iqdb.org/", "file", img, "image.jpg", mapOf(
            "User-Agent" to UA_PC, "Origin" to "https://iqdb.org", "Referer" to "https://iqdb.org/",
            "Accept" to "text/html,application/xhtml+xml",
        ), 15_000)
        if (c.responseCode !in 200..299) return null
        val html = readAll(c)
        if (html.isBlank()) return null
        val cands = ArrayList<Pair<String, String>>()
        Regex("""<td>\s*<a[^>]+href="([^"]+)"[^>]*>([\s\S]*?)</a>\s*</td>\s*<td[^>]*>\s*([0-9.]+)%?""").findAll(html).forEach { m ->
            val title = cleanHtml(m.groupValues[2]).take(160)
            if (title.isNotBlank()) cands += title to "${m.groupValues[3]}%"
        }
        if (cands.isEmpty()) {
            Regex("""<td>\s*<a[^>]+href="([^"]+)"[^>]*>([\s\S]*?)</a>\s*</td>""").findAll(html).take(6).forEach { m ->
                val title = cleanHtml(m.groupValues[2]).take(160)
                if (title.isNotBlank() && !title.contains("IQDB", true)) cands += title to ""
            }
        }
        if (cands.isEmpty()) return null
        val out = StringBuilder("【IQDB 插画/动画图库 · 直接用图片匹配】\n")
        cands.take(5).forEachIndexed { i, (t, score) -> out.append("${i + 1}. $t${if (score.isNotBlank()) "（相似度 $score）" else ""}\n") }
        out.append("提示：若标题里出现 Pixiv/画师/角色名，可再用 web_search 核实。")
        return out.toString().trim()
    }

    // ---------------------------------------------------------------- 百度识图

    private fun baidu(img: ByteArray): String? {
        val upload = "https://graph.baidu.com/upload?tn=pc&from=pc&image_source=PC_UPLOAD_SEARCH_FILE"
        val c = multipart(upload, "image", img, "image.jpg", mapOf(
            "User-Agent" to UA_PC, "Origin" to "https://graph.baidu.com", "Referer" to "https://graph.baidu.com/pcpage/index?tpl_from=pc",
        ), 12_000)
        val code = c.responseCode
        val body = readAll(c)
        if (code !in 200..299) return null
        val j = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (j.optInt("status", -1) != 0) return null
        val data = j.optJSONObject("data") ?: return null
        val pageUrl = data.optString("url").takeIf { it.startsWith("http") } ?: return null
        val out = StringBuilder()
        out.append("【百度识图 · 用图片直接反向搜索】\n结果页（可在浏览器打开查看全部相似图）：").append(pageUrl).append("\n")
        val html = runCatching { getText(pageUrl, UA_PC, 12_000) }.getOrNull()
        if (!html.isNullOrBlank()) {
            val titles = ArrayList<String>(); val hosts = ArrayList<String>(); val urls = ArrayList<String>()
            Regex("\"fromPageTitleEnc\"\\s*:\\s*\"(.*?)\"").findAll(html).forEach { titles += unescape(it.groupValues[1]) }
            Regex("\"fromURLHost\"\\s*:\\s*\"(.*?)\"").findAll(html).forEach { hosts += unescape(it.groupValues[1]) }
            Regex("\"fromURL\"\\s*:\\s*\"(.*?)\"").findAll(html).forEach { urls += unescape(it.groupValues[1]) }
            if (titles.isEmpty()) {
                Regex("\"title\"\\s*:\\s*\"(.*?)\"").findAll(html).map { unescape(it.groupValues[1]) }
                    .filter { it.length in 4..120 && !it.startsWith("http") }.take(12).forEach { titles += it }
            }
            val n = minOf(titles.size, hosts.size, urls.size, 10)
            if (n > 0) {
                out.append("识别出的最相关候选：\n")
                for (i in 0 until n) out.append("${i + 1}. ${titles[i]} — ${hosts[i]} ${urls[i]}\n")
            } else if (titles.isNotEmpty()) {
                out.append("候选标题：\n")
                titles.take(10).forEachIndexed { i, t -> out.append("${i + 1}. $t\n") }
            }
            val guess = Regex("\"guessWord\"\\s*:\\s*\"(.*?)\"").findAll(html).map { unescape(it.groupValues[1]) }.distinct().take(6).toList()
            if (guess.isNotEmpty()) out.append("识图主体词：").append(guess.joinToString("、")).append("\n")
        }
        return out.toString().trim()
    }

    private fun getText(url: String, ua: String, timeoutMs: Int): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.setRequestProperty("User-Agent", ua)
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
        return readAll(c)
    }

    private fun unescape(s: String): String = runCatching {
        Regex("\\\\u([0-9a-fA-F]{4})").replace(s) { m -> m.groupValues[1].toInt(16).toChar().toString() }
            .replace("\\\"", "\"").replace("\\/", "/").replace("\\n", " ")
            .replace(Regex("<[^>]+>"), "").trim()
    }.getOrDefault(s)

    private fun unescapeHtml(s: String): String = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
}
