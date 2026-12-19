package com.iris.localai.agent.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** full 版内置的离线 OCR（ML Kit 中文 + 拉丁文字，无需联网）。 */
class FullImageOcr : ImageOcr {
    override suspend fun recognize(path: String): String = withContext(Dispatchers.IO) {
        val raw = BitmapFactory.decodeFile(path) ?: return@withContext ""
        val bmp = try {
            val longest = maxOf(raw.width, raw.height)
            if (longest > 2048) {
                val k = 2048f / longest
                Bitmap.createScaledBitmap(raw, (raw.width * k).toInt().coerceAtLeast(1), (raw.height * k).toInt().coerceAtLeast(1), true)
            } else raw
        } catch (_: Throwable) { raw }
        try {
            val r = recognizer()
            val text = Tasks.await(r.process(InputImage.fromBitmap(bmp, 0)), 20, TimeUnit.SECONDS)
            text.textBlocks.flatMap { it.lines }.mapNotNull { it.text.trim().takeIf { t -> t.isNotEmpty() } }.joinToString("\n")
        } finally {
            if (bmp !== raw) bmp.recycle()
            if (!raw.isRecycled) raw.recycle()
        }
    }

    private fun recognizer(): TextRecognizer = INSTANCE ?: synchronized(this) {
        INSTANCE ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).also { INSTANCE = it }
    }

    private companion object {
        @Volatile private var INSTANCE: TextRecognizer? = null
    }
}
