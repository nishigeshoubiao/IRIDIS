package com.iris.localai.agent.mcp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.iris.localai.agent.tools.AgentTool
import com.iris.localai.data.Attachment
import com.iris.localai.data.AttachmentKind
import com.iris.localai.util.io.Attachments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 3.6.5/3.6.6：把 MCP 工具参数里的 `@attachment...` 占位符替换成附件的真实内容。
 * 模型调用任何 MCP 工具时，只要把某个参数值写成占位符，App 会在发请求前把用户本轮发来的
 * 图片/文件读出来填进去（远程 MCP 是 JSON-RPC，二进制只能 base64 / data URI）：
 *
 *   @attachment:1             → data:<mime>;base64,...（默认，image_url 等接受 data URI 的字段）
 *   @attachment_datauri:1     → 同上
 *   @attachment_b64:1         → 纯 base64 字符串（image_base64 数组里的一个元素）
 *   @attachment_text:1        → UTF-8 文本（文本/文档）
 *   @attachment_path:1        → 本机绝对路径
 *   @attachment_array:1       → 字符串数组，每个元素是 data URI（image_urls 之类）
 *   @attachment_b64_array:1   → 字符串数组，每个元素是纯 base64（image_base64 之类，Apify）
 *   @attachments_b64          → 全部附件的纯 base64 数组
 *   ref 可以是 1 起的编号、文件名、去扩展名的文件名；数组里可用逗号写多个：@attachment_b64_array:1,2
 *   或 all / * / 全部。
 *
 * 只允许读取 env.attachments 里列出的文件，模型没法借它读任意路径。
 */
object AttachmentPlaceholder {
    /** 单个附件能塞进 MCP 参数的上限（原始字节）；超过给模型明确报错而不是 OOM。 */
    const val MAX_BYTES: Long = 16L * 1024 * 1024
    /** 图片超过这个大小时自动压成 JPEG 再传。 */
    private const val IMAGE_SHRINK_BYTES: Long = 6L * 1024 * 1024
    private const val IMAGE_MAX_SIDE = 3072

    private val rx = Regex(
        "@attachment(?:_(b64|base64|text|path|uri|datauri))?:([^\\s\"'<>，,；;]+)",
        RegexOption.IGNORE_CASE,
    )
    private val rxArray = Regex(
        "@(?:attachment_(?:datauri_|uri_)?array|attachment_b64_array|attachment_base64_array):(\\S+)|@attachments_(?:b64|base64)(?::(\\S+))?",
        RegexOption.IGNORE_CASE,
    )

    fun hasPlaceholder(e: JsonElement): Boolean = when (e) {
        is JsonPrimitive -> e.isString && e.content.contains("@attachment")
        is JsonObject -> e.values.any(::hasPlaceholder)
        is JsonArray -> e.any(::hasPlaceholder)
        else -> false
    }

    /** 返回替换后的参数树；找不到附件 / 超限时抛 IllegalArgumentException（中文原因）。 */
    fun resolve(args: JsonObject, attachments: List<Attachment>, schema: JsonObject? = null): JsonObject {
        if (attachments.isEmpty()) return args
        val cache = HashMap<String, String>()
        fun payloadFor(mode: String, a: Attachment): String =
            cache.getOrPut("$mode|${a.path}") { buildPayload(mode.lowercase(), a, attachments) }
        fun payload(mode: String, ref: String): String = payloadFor(mode, lookup(ref, attachments))

        fun walk(e: JsonElement): JsonElement = when (e) {
            is JsonObject -> JsonObject(e.mapValues { walk(it.value) })
            is JsonArray -> JsonArray(e.flatMap { elem ->
                // 模型把 "@attachment_b64_array:1" 放进数组里（["@attachment_b64_array:1"]）时展开，避免嵌套数组
                val walked = walk(elem)
                val prim = elem as? JsonPrimitive
                if (prim != null && prim.isString && rxArray.matchEntire(prim.content.trim()) != null && walked is JsonArray) walked else listOf(walked)
            })
            is JsonPrimitive -> {
                if (!e.isString) e else {
                    val s = e.content
                    if (!s.contains("@attachment")) e else {
                        val trimmed = s.trim()
                        val arr = rxArray.matchEntire(trimmed)
                        if (arr != null) {
                            val rawRef = arr.groupValues[1].ifEmpty { arr.groupValues[2] }.ifBlank { "all" }
                            val isB64 = trimmed.contains("b64", ignoreCase = true) || trimmed.contains("base64", ignoreCase = true)
                            val targets = lookupMany(rawRef, attachments)
                            if (targets.isEmpty()) throw IllegalArgumentException(missing(rawRef, attachments))
                            JsonArray(targets.map { JsonPrimitive(payloadFor(if (isB64) "b64" else "uri", it)) })
                        } else {
                            JsonPrimitive(rx.replace(s) { m ->
                                val mode = m.groupValues[1].ifEmpty { "uri" }
                                payload(mode, m.groupValues[2])
                            })
                        }
                    }
                }
            }
            else -> e
        }
        var out: JsonObject = if (hasPlaceholder(args)) (walk(args) as? JsonObject ?: args) else args
        val fields = imageFields(schema)
        if (fields.isNotEmpty()) {
            // 1) 模型把 @attachment:1 填进了 image_url（变成 data URI），但工具 schema 有 base64 字段：
            //    改放到 base64 字段并去掉 image_url（Apify 的 Google Lens 等只收公开 URL 或 base64，收不了 data URI）。
            val b64 = fields.firstOrNull { it.isBase64 }
            val urlField = fields.firstOrNull { !it.isBase64 }
            if (b64 != null && urlField != null) {
                val v = out[urlField.name] as? JsonPrimitive
                val orig = args[urlField.name] as? JsonPrimitive
                if (v != null && v.isString && v.content.startsWith("data:") && orig?.content?.contains("@attachment") == true) {
                    out = JsonObject(out.filterKeys { it != urlField.name } + (b64.name to fieldValue(b64, attachments) { m, a -> payloadFor(m, a) }))
                }
            }
            // 2) 模型完全没给图片参数（或给了没替换的占位符）：直接把用户这张图自动填进第一个图片字段。
            fun present(f: ImgField): Boolean {
                val v = out[f.name] ?: return false
                return when (v) {
                    is JsonPrimitive -> v.isString && v.content.isNotBlank() && !v.content.contains("@attachment")
                    is JsonArray -> v.isNotEmpty()
                    else -> true
                }
            }
            if (fields.none(::present) && attachments.any { it.kind == AttachmentKind.IMAGE }) {
                val f = fields.first()
                out = JsonObject(out + (f.name to fieldValue(f, attachments) { m, a -> payloadFor(m, a) }))
            }
        }
        return out
    }

    private data class ImgField(val name: String, val type: String, val isBase64: Boolean, val isArray: Boolean)

    private fun jsonType(o: JsonObject): String = when (val ty = o["type"]) {
        is JsonPrimitive -> ty.content
        is JsonArray -> ty.mapNotNull { (it as? JsonPrimitive)?.content }.firstOrNull { it != "null" } ?: "string"
        else -> "string"
    }

    /** schema 里能收图片的字段，按「base64 数组 > base64 字符串 > url > 其它」排序。 */
    private fun imageFields(schema: JsonObject?): List<ImgField> {
        val props = schema?.get("properties") as? JsonObject ?: return emptyList()
        val out = ArrayList<ImgField>()
        for ((name, raw) in props) {
            val o = raw as? JsonObject ?: continue
            val desc = (o["description"] as? JsonPrimitive)?.content.orEmpty()
            val n = name.lowercase()
            val imageish = n.contains("image") || n.contains("img") || n.contains("photo") ||
                n.contains("picture") || n.contains("base64") || n.contains("b64") ||
                Regex("(?i)(image|photo|picture)").containsMatchIn(desc.take(100))
            if (!imageish) continue
            val type = jsonType(o)
            val isArray = type == "array"
            val isB64 = n.contains("base64") || n.contains("b64")
            out += ImgField(name, type, isB64, isArray)
        }
        return out.sortedBy { f -> when {
            f.isBase64 && f.isArray -> 0
            f.isBase64 -> 1
            f.name.contains("url", true) -> 2
            else -> 3
        } }
    }

    private fun fieldValue(f: ImgField, atts: List<Attachment>, payloadFor: (String, Attachment) -> String): JsonElement {
        val imgs = atts.filter { it.kind == AttachmentKind.IMAGE }.ifEmpty { atts }
        return when {
            f.isBase64 && f.isArray -> JsonArray(imgs.map { JsonPrimitive(payloadFor("b64", it)) })
            f.isBase64 -> JsonPrimitive(payloadFor("b64", imgs.first()))
            f.isArray -> JsonArray(imgs.map { JsonPrimitive(payloadFor("uri", it)) })
            else -> JsonPrimitive(payloadFor("uri", imgs.first()))
        }
    }

    private fun missing(ref: String, list: List<Attachment>) =
        "找不到附件「$ref」。本轮附件：" + list.mapIndexed { i, x -> "#${i + 1} ${x.name}" }.joinToString("，")

    private fun lookup(ref: String, list: List<Attachment>): Attachment {
        val r = ref.trim().trimEnd('.', '。', ')', '）', ']', '】')
        r.toIntOrNull()?.let { n -> list.getOrNull(n - 1)?.let { return it } }
        val lower = r.lowercase()
        return list.firstOrNull { it.name.lowercase() == lower }
            ?: list.firstOrNull { it.name.substringBeforeLast('.').lowercase() == lower }
            ?: list.firstOrNull { it.name.lowercase().startsWith(lower) && lower.length >= 3 }
            ?: throw IllegalArgumentException(missing(ref, list))
    }

    private fun lookupMany(rawRef: String, list: List<Attachment>): List<Attachment> {
        val r = rawRef.trim().lowercase()
        if (r == "all" || r == "*" || r == "全部" || r == "全部附件") return list
        return rawRef.split(',').mapNotNull { tok ->
            runCatching { lookup(tok.trim(), list) }.getOrNull()
        }.distinctBy { it.path }
    }

    private fun buildPayload(mode: String, a: Attachment, list: List<Attachment>): String {
        if (mode == "path") return a.path
        val file = File(a.path)
        if (!file.isFile) throw IllegalArgumentException("附件「${a.name}」已不存在，请用户重新发送")
        if (mode == "text") {
            a.text?.let { return it }
            val bytes = file.readBytes()
            val t = Attachments.fullTextOf(bytes)
                ?: throw IllegalArgumentException("附件「${a.name}」是二进制文件，不能用 @attachment_text，请用 @attachment:${indexIn(list, a)} 上传 base64")
            return if (t.length <= Attachments.MAX_TEXT_CHARS) t else t.substring(0, Attachments.MAX_TEXT_CHARS)
        }
        var bytes = file.readBytes()
        if (bytes.size > MAX_BYTES) throw IllegalArgumentException("附件「${a.name}」太大（${Attachments.sizeLabel(bytes.size.toLong())}），MCP 上传上限 16 MB")
        if (bytes.isEmpty()) throw IllegalArgumentException("附件「${a.name}」是空文件")
        var mime = mimeOf(a)
        if (a.kind == AttachmentKind.IMAGE && bytes.size > IMAGE_SHRINK_BYTES) {
            shrinkImage(bytes)?.let { (out, m) -> bytes = out; mime = m }
        }
        if (bytes.size > MAX_BYTES) throw IllegalArgumentException("附件「${a.name}」太大（${Attachments.sizeLabel(bytes.size.toLong())}），MCP 上传上限 16 MB")
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return if (mode == "b64" || mode == "base64") b64 else "data:$mime;base64,$b64"
    }

    private fun indexIn(list: List<Attachment>, a: Attachment): Int =
        list.indexOfFirst { it.path == a.path }.let { if (it >= 0) it + 1 else 1 }

    private fun mimeOf(a: Attachment): String {
        a.mime?.takeIf { it.isNotBlank() && it != "application/octet-stream" }?.let { return it }
        return when (a.name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "heic" -> "image/heic"
            "pdf" -> "application/pdf"
            "txt", "md", "csv", "json", "log" -> "text/plain"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "mp4" -> "video/mp4"
            else -> "application/octet-stream"
        }
    }

    /** 大图缩到最长边 [IMAGE_MAX_SIDE] 的 JPEG(86)，返回 (字节, "image/jpeg")；失败返回 null 用原图。 */
    private fun shrinkImage(src: ByteArray): Pair<ByteArray, String>? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(src, 0, src.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= IMAGE_MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(src, 0, src.size, opts) ?: return null
        val scale = IMAGE_MAX_SIDE.toFloat() / maxOf(bmp.width, bmp.height)
        val out = if (scale < 1f) Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * scale).toInt().coerceAtLeast(1),
            (bmp.height * scale).toInt().coerceAtLeast(1),
            true,
        ) else bmp
        val baos = java.io.ByteArrayOutputStream()
        val ok = out.compress(Bitmap.CompressFormat.JPEG, 86, baos)
        if (out !== bmp) out.recycle()
        bmp.recycle()
        if (!ok) return null
        baos.toByteArray() to "image/jpeg"
    }.getOrNull()
}

/**
 * 3.6.6：从已加载的 MCP 工具 schema 里找出“能收图片/文件”的参数，给附件的提示块追加一行用法。
 * 这样模型（尤其小模型）不会去问用户要图片链接，也不会把 @attachment 填到无关字段。
 */
object McpAttachHints {
    private val imageKey = Regex("(?i)(image|img|photo|picture|file|upload|attach|base64|media|blob)")
    private val uploadWord = Regex("(?i)(image|photo|picture|file|upload|attach|base64|media)")

    /** 例如：`- mcp_x_johnvc_google-lens-api：image_base64 → @attachment_b64_array:1`（有 base64 字段时优先它） */
    fun build(tools: List<AgentTool>): List<String> {
        val out = ArrayList<String>()
        for (t in tools) {
            val tool = t as? McpTool ?: continue
            val schema = tool.info.schemaJson() ?: continue
            val props = schema["properties"] as? JsonObject ?: continue
            val req = (schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { c -> c.isNotBlank() } }?.toSet().orEmpty()
            data class Hit(val b64: Boolean, val text: String)
            val hits = ArrayList<Hit>()
            for ((name, raw) in props) {
                val o = raw as? JsonObject ?: continue
                val desc = (o["description"] as? JsonPrimitive)?.content.orEmpty()
                if (!imageKey.containsMatchIn(name) && !uploadWord.containsMatchIn(desc.take(80))) continue
                val type = when (val ty = o["type"]) {
                    is JsonPrimitive -> ty.content
                    is JsonArray -> ty.mapNotNull { (it as? JsonPrimitive)?.content }.firstOrNull { it != "null" }
                    else -> null
                } ?: "string"
                val isB64 = name.contains("base64", true) || name.contains("b64", true)
                val ph = when (type) {
                    "array" -> if (isB64) "@attachment_b64_array:1" else "@attachment_array:1"
                    "string", "any" -> if (isB64) "@attachment_b64:1" else "@attachment:1"
                    else -> continue
                }
                hits += Hit(isB64, "$name" + (if (name in req) "" else "?") + " → $ph")
            }
            // 工具同时有 base64 和 url 字段时只提示 base64（data URI 很多 actor 不收）；没有 base64 才提示 url 字段。
            val b64 = hits.filter { it.b64 }
            val chosen = (if (b64.isNotEmpty()) b64 else hits).take(3).map { it.text }
            if (chosen.isNotEmpty()) out += "- ${t.name}：" + chosen.joinToString("；")
        }
        return out.take(4)
    }
}