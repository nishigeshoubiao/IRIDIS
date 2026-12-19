package com.iris.localai.videogen

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/** 3.7.14：把 AI 生成的若干关键帧按「推近/平移」运镜编码成 H.264 MP4（本地 MediaCodec，不联网）。 */
object VideoEncoder {
    fun encode(keyframes: List<Bitmap>, out: File, width: Int = 512, height: Int = 512, fps: Int = 12, totalFrames: Int = 72): Result<File> = runCatching {
        require(keyframes.isNotEmpty()) { "没有可编码的画面" }
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, width * height * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var track = -1
        val info = MediaCodec.BufferInfo()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val frameBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val frameCanvas = Canvas(frameBmp)

        fun drain(end: Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, if (end) 10_000 else 0)
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!end || System.nanoTime() > deadline) break
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                } else if (idx >= 0) {
                    val buf = codec.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && buf != null && muxerStarted) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }

        fun fillYuv(img: Image, bmp: Bitmap) {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            val yPlane = img.planes[0]
            val uPlane = img.planes[1]
            val vPlane = img.planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val yRow = yPlane.rowStride
            val yPix = yPlane.pixelStride
            val uvRow = uPlane.rowStride
            val uvPix = uPlane.pixelStride
            var p = 0
            for (j in 0 until h) {
                for (i in 0 until w) {
                    val c = pixels[p++]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                    yBuf.put(j * yRow + i * yPix, y.coerceIn(16, 235).toByte())
                    if ((i and 1) == 0 && (j and 1) == 0) {
                        val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                        val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                        val idx = (j / 2) * uvRow + (i / 2) * uvPix
                        uBuf.put(idx, u.coerceIn(16, 240).toByte())
                        vBuf.put(idx, v.coerceIn(16, 240).toByte())
                    }
                }
            }
        }

        try {
            codec.start()
            val segment = (totalFrames / keyframes.size).coerceAtLeast(1)
            var sent = 0
            for (f in 0 until totalFrames) {
                val k = (f / segment).coerceAtMost(keyframes.lastIndex)
                val local = f - k * segment
                val denom = (segment - 1).coerceAtLeast(1).toFloat()
                val t = (local / denom).coerceIn(0f, 1f)
                val bmp = keyframes[k]
                // 交替推近/拉远 + 轻微平移，让关键帧有连续运动
                val zoom = if (k % 2 == 0) 1.0f + 0.10f * t else 1.10f - 0.10f * t
                val scale = maxOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height) * zoom
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                val pan = (t - 0.5f) * width * 0.04f
                val left = (width - dw) / 2f + pan
                val top = (height - dh) / 2f - pan * 0.5f
                frameCanvas.drawColor(Color.BLACK)
                frameCanvas.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), paint)

                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val img = codec.getInputImage(inIdx)
                    if (img != null) {
                        fillYuv(img, frameBmp)
                        codec.queueInputBuffer(inIdx, 0, 0, f * 1_000_000L / fps, 0)
                        sent++
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, f * 1_000_000L / fps, 0)
                        sent++
                    }
                }
                drain(false)
            }
            // 补发 EOS（有的编码器要求带 cookie 的输入帧不入队，直接用空 buffer 发结束标记）
            val eosIdx = codec.dequeueInputBuffer(50_000)
            if (eosIdx >= 0) codec.queueInputBuffer(eosIdx, 0, 0, sent * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        } finally {
            frameBmp.recycle()
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
        }
        check(out.isFile && out.length() > 0) { "视频编码失败" }
        out
    }
}
