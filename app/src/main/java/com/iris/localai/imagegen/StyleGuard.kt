package com.iris.localai.imagegen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import kotlin.math.abs

/**
 * 3.7.139：图生图风格保护。
 * 本地 MOSS-Image 在 img2img 时容易把二次元动漫参考图重绘成半写实/3D 海报，因为聊天模型看不见参考图，
 * 提示词里没有「保持二次元画风」；这里按参考图（简单像素特征）+ 提示词识别动漫插画，自动追加
 * 2D 动漫/赛璐璐画风约束与写实负面词，并把默认重绘强度 0.75 稍降到 0.68，避免把画风洗成三次元。
 */
object StyleGuard {
    private const val TAG = "IrisStyleGuard"

    private val ANIME_WORDS = Regex("(?i)(二次元|动漫|动画风|动画风格|插画|漫画风|卡通|赛璐璐|平涂|日系|anime|manga|cel[ -]?shad|2d illustration|2d anime|illustration)")
    private val REAL_WORDS = Regex("(?i)(真人化|变成真人|写成真人|写实化|照片级|真实照片|photorealistic|realistic photo|real person|cosplay|3d render|3d渲染|三维渲染|真人电影)")

    private const val ANIME_SUFFIX = "。严格保持参考图的二次元动漫插画画风与角色设计：2D anime illustration, cel shading, clean line art, flat colors, anime key visual；人物保持动漫面部比例、二次元眼睛和手绘线条，绝对不要真人化、不要写实皮肤、不要3D渲染或CG电影感。必须画参考图中的同一角色：发型、发色、瞳色、发饰、服装和配饰与参考图一致，禁止换成其他角色或泛化黑发校服少女。只按用户要求改变构图、背景、光线和文字排版。"
    private const val NEUTRAL_SUFFIX = "。严格保持参考图原有画风、人物造型和配色，保持参考图中的同一角色（发型、发色、服装、配饰一致），不要换成其他角色，不要改变成与参考图不同的画风。"
    private const val ANIME_NEGATIVE = "photorealistic, realistic photo, 3D render, CGI, real person, cosplay, realistic skin texture, realistic face, 写实, 真人, 三次元, 3D渲染"

    data class Result(val prompt: String, val negative: String, val strength: Float, val anime: Boolean)

    /** Apply to a MOSS NPU img2img request (returns [req] unchanged for txt2img). */
    fun apply(req: ImageRequest): ImageRequest {
        val path = req.initImagePath ?: return req
        val text = req.prompt
        val asksReal = REAL_WORDS.containsMatchIn(text)
        val asksAnime = ANIME_WORDS.containsMatchIn(text)
        val anime = !asksReal && (asksAnime || looksAnime(File(path)))
        if (anime) {
            val prompt = if (text.contains("二次元动漫插画画风")) text else text.trimEnd('。', '.', ' ', '，', ',') + ANIME_SUFFIX
            val neg = listOf(req.negative.trim(), ANIME_NEGATIVE).filter { it.isNotEmpty() }.joinToString(", ")
            val strength = if (abs(req.strength - 0.75f) < 0.001f) 0.68f else req.strength
            Log.i(TAG, "anime reference guarded: strength=$strength promptSuffix=${ANIME_SUFFIX.length}chars")
            return req.copy(prompt = prompt, negative = neg, strength = strength)
        }
        if (req.prompt.contains("严格保持参考图原有画风")) return req
        Log.i(TAG, "reference guarded (neutral style lock)")
        return req.copy(prompt = req.prompt.trimEnd('。', '.', ' ', '，', ',') + NEUTRAL_SUFFIX)
    }

    /** Simple on-device illustration heuristic: flat cel-shaded colour blocks + saturated palette + few colours. */
    fun looksAnime(file: File): Boolean = runCatching {
        if (!file.isFile) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleFor(maxOf(bounds.outWidth, bounds.outHeight), 96)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeFile(file.path, opts) ?: return false
        val w: Int; val h: Int; val px: IntArray
        try {
            w = bmp.width; h = bmp.height
            if (w < 16 || h < 16) return false
            px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
        } finally { bmp.recycle() }
        val colors = HashSet<Int>()
        var colorful = 0
        var flat = 0
        var total = 0
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val p = px[row + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                val sat = if (mx > 0) (mx - mn).toFloat() / mx else 0f
                if (mx > 45 && sat > 0.28f) colorful++
                colors.add(((r shr 5) shl 10) or ((g shr 5) shl 5) or (b shr 5))
                if (x + 1 < w) {
                    val q = px[row + x + 1]
                    val d = abs(r - ((q ushr 16) and 0xFF)) + abs(g - ((q ushr 8) and 0xFF)) + abs(b - (q and 0xFF))
                    if (d < 24) flat++
                    total++
                }
            }
        }
        if (total == 0) return false
        val flatRatio = flat.toFloat() / total
        val colorfulRatio = colorful.toFloat() / (w * h)
        val colorRatio = colors.size.toFloat() / (w * h)
        val anime = flatRatio > 0.48f && colorfulRatio > 0.18f && colorRatio < 0.18f
        Log.i(TAG, "looksAnime=${file.name}: flat=%.2f colorful=%.2f colors=%.2f -> %s".format(flatRatio, colorfulRatio, colorRatio, anime))
        anime
    }.getOrElse { false }

    private fun sampleFor(maxSide: Int, target: Int): Int {
        var s = 1
        while (maxSide / s > target) s *= 2
        return s
    }
}
