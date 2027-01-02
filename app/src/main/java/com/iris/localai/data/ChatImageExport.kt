package com.iris.localai.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 3.7.238：把一段对话排成可分享的长图（不依赖系统滚动截屏）。
 * 与 DeepSeek / 微博常见的「对话长图」类似：深色卡片、你/助手气泡，按消息从上到下排；
 * 超过单张高度上限时自动切成多页 PNG，由分享面板一次发出。
 */
object ChatImageExport {
    data class Message(
        val id: String,
        val fromUser: Boolean,
        val author: String,
        val text: String,
    )

    /** 单张最长像素：太高会占大量内存，超过就分页。 */
    const val PAGE_MAX_HEIGHT = 7200
    const val WIDTH = 900

    private const val EDGE = 44f
    private const val CONTENT_W = WIDTH - EDGE * 2
    private const val BUBBLE_PAD_H = 30f
    private const val BUBBLE_PAD_V = 24f
    private const val ROLE_H = 40
    private const val MESSAGE_GAP = 36

    private const val C_BG = 0xFF101218.toInt()
    private const val C_TITLE = 0xFFF5F7FB.toInt()
    private const val C_SUBTITLE = 0xFF8E98AA.toInt()
    private const val C_ROLE = 0xFF9AA6B8.toInt()
    private const val C_TEXT = 0xFFF2F4F8.toInt()
    private const val C_USER_BUBBLE = 0xFF2F6FE0.toInt()
    private const val C_AI_BUBBLE = 0xFF20242D.toInt()
    private const val C_FOOTER = 0xFF6E7685.toInt()

    /**
     * 渲染并保存 PNG。返回按页顺序排列的文件；[outDir] 需要已存在或可创建。
     * 全部为空消息时返回空列表。
     */
    fun render(outDir: File, title: String, subtitle: String, messages: List<Message>, footer: String): List<File> {
        if (messages.isEmpty()) return emptyList()
        outDir.mkdirs()

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = C_TITLE; textSize = 40f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = C_SUBTITLE; textSize = 24f
        }
        val rolePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = C_ROLE; textSize = 25f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = C_TEXT; textSize = 32f
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = C_FOOTER; textSize = 22f; textAlign = Paint.Align.CENTER
        }
        val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        val headerTop = 56
        val titleLayout = staticLayout(title.ifBlank { " " }, titlePaint, CONTENT_W.toInt(), maxLines = 2)
        val subtitleLayout = staticLayout(subtitle, subtitlePaint, CONTENT_W.toInt(), maxLines = 2)
        val headerBottom = headerTop + titleLayout.height + 14 + subtitleLayout.height
        val firstMessageTop = headerBottom + 42

        var cursor = firstMessageTop
        val blocks = ArrayList<MessageBlock>()
        for (m in messages) {
            val text = m.text.trim()
            if (text.isEmpty()) continue
            val maxTextW = if (m.fromUser) 560f else CONTENT_W - BUBBLE_PAD_H * 2
            val desired = ceil(Layout.getDesiredWidth(text, bodyPaint)).toFloat()
            val textW = max(72f, min(maxTextW, desired))
            val layout = staticLayout(text, bodyPaint, textW.toInt())
            val maxLine = (0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it) } ?: textW
            val bubbleTextW = min(maxTextW, max(72f, ceil(maxLine.toFloat() + 2f)))
            val finalLayout = if (bubbleTextW.toInt() != textW.toInt()) staticLayout(text, bodyPaint, bubbleTextW.toInt()) else layout
            val bubbleW = BUBBLE_PAD_H * 2 + bubbleTextW
            val bubbleH = BUBBLE_PAD_V * 2 + finalLayout.height
            val bubbleTop = cursor + ROLE_H
            val bubbleLeft = if (m.fromUser) WIDTH - EDGE - bubbleW else EDGE
            blocks += MessageBlock(
                role = m.author.ifBlank { if (m.fromUser) "你" else "IRIDIS" },
                fromUser = m.fromUser,
                roleY = cursor + 26,
                bubbleLeft = bubbleLeft,
                bubbleTop = bubbleTop,
                bubbleW = bubbleW,
                bubbleH = bubbleH.toFloat(),
                textX = bubbleLeft + BUBBLE_PAD_H,
                textY = bubbleTop + BUBBLE_PAD_V.toInt(),
                layout = finalLayout,
            )
            cursor = bubbleTop + bubbleH.toInt() + MESSAGE_GAP
        }
        if (blocks.isEmpty()) return emptyList()

        val footerBaseline = cursor + 34
        val totalHeight = footerBaseline + 54

        val files = ArrayList<File>()
        val stamp = System.currentTimeMillis()
        var pageTop = 0
        var pageIndex = 1
        while (pageTop < totalHeight) {
            val pageH = min(PAGE_MAX_HEIGHT, totalHeight - pageTop)
            val bmp = Bitmap.createBitmap(WIDTH, pageH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(C_BG)
                canvas.save()
                canvas.translate(0f, -pageTop.toFloat())

                // Header
                canvas.save()
                canvas.translate(EDGE, headerTop.toFloat())
                titleLayout.draw(canvas)
                canvas.translate(0f, (titleLayout.height + 14).toFloat())
                subtitleLayout.draw(canvas)
                canvas.restore()

                // Messages
                for (b in blocks) {
                    val blockBottom = b.bubbleTop + b.bubbleH
                    if (blockBottom < pageTop || b.roleY - 40 > pageTop + pageH) continue
                    val rp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C_ROLE; textSize = rolePaint.textSize; typeface = rolePaint.typeface }
                    if (b.fromUser) {
                        canvas.drawText(b.role, WIDTH - EDGE - 6f - rp.measureText(b.role), b.roleY.toFloat(), rp)
                    } else {
                        canvas.drawText(b.role, EDGE + 6f, b.roleY.toFloat(), rp)
                    }
                    bubblePaint.color = if (b.fromUser) C_USER_BUBBLE else C_AI_BUBBLE
                    val rect = RectF(b.bubbleLeft, b.bubbleTop.toFloat(), b.bubbleLeft + b.bubbleW, b.bubbleTop + b.bubbleH)
                    canvas.drawRoundRect(rect, 32f, 32f, bubblePaint)
                    canvas.save()
                    canvas.translate(b.textX, b.textY.toFloat())
                    b.layout.draw(canvas)
                    canvas.restore()
                }

                // Footer (only on the last page)
                if (totalHeight <= pageTop + pageH) {
                    canvas.drawText(footer, WIDTH / 2f, footerBaseline.toFloat(), footerPaint)
                }
                canvas.restore()
                val f = File(outDir, "chat_${stamp}_${pageIndex}.png")
                FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
                files += f
            } finally {
                bmp.recycle()
            }
            pageTop += pageH
            pageIndex++
        }
        return files
    }

    private data class MessageBlock(
        val role: String,
        val fromUser: Boolean,
        val roleY: Int,
        val bubbleLeft: Float,
        val bubbleTop: Int,
        val bubbleW: Float,
        val bubbleH: Float,
        val textX: Float,
        val textY: Int,
        val layout: StaticLayout,
    )

    private fun staticLayout(text: String, paint: TextPaint, width: Int, maxLines: Int = Int.MAX_VALUE): StaticLayout {
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.34f)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
        if (maxLines != Int.MAX_VALUE) {
            builder.setMaxLines(maxLines).setEllipsize(TextUtils.TruncateAt.END)
        }
        return builder.build()
    }
}
