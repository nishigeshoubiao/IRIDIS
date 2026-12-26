package com.iris.localai.videogen

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 3.7.122: 把 MiniMax H3 生成的 NMA1 音轨用系统 AAC-LC 编码器压成 AAC，并无损复制视频轨后合成到一个 MP4。
 * 逻辑移植自 Nightmare 的 AudioMux.muxPcm（只保留 H3 PCM 合成部分）。
 */
object AudioMuxPcm {
    private const val AAC_BITRATE = 192_000

    class Pcm(val rate: Int, val channels: Int, val samples: ShortArray) {
        val seconds: Double get() = samples.size.toDouble() / channels.coerceAtLeast(1) / rate.coerceAtLeast(1)
    }

    /** "NMA1" + int32 LE rate/channels + int64 LE frames + float32 LE 交错采样。 */
    fun readNma1(bytes: ByteArray): Pcm? {
        if (bytes.size < 20 || String(bytes, 0, 4, Charsets.US_ASCII) != "NMA1") return null
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.position(4)
        val rate = b.int
        val channels = b.int
        val frames = b.long
        if (rate <= 0 || channels !in 1..2 || frames < 0) return null
        val n = minOf(frames * channels, ((bytes.size - 20) / 4).toLong()).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) out[i] = (b.float.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        return Pcm(rate, channels, out)
    }

    /**
     * 把 [pcm] 合入 [clip]（覆盖原文件）。失败返回 false 并保留原视频（静音版），原因写入 [log]。
     * 成功返回 true。
     */
    fun muxPcm(clip: File, pcm: File, log: (String) -> Unit): Boolean {
        val sound = runCatching { readNma1(pcm.readBytes()) }.getOrNull()
            ?: run { log("H3 音轨格式无效，输出静音视频"); return false }
        if (sound.samples.isEmpty()) {
            log("H3 音轨为空，输出静音视频")
            return false
        }
        val tmp = File(clip.parentFile, clip.name + ".audio")
        val video = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            video.setDataSource(clip.absolutePath)
            val vt = (0 until video.trackCount).first {
                video.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            video.selectTrack(vt)
            val vf = video.getTrackFormat(vt)
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sound.rate, sound.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 256 shl 10)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { codec = it }
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            // 先完整编码所有音频包：必须先拿到编码器的 outputFormat 才能加音轨。
            val packets = ArrayList<Pair<ByteArray, Long>>()
            var outFormat: MediaFormat? = null
            val info = MediaCodec.BufferInfo()
            var fed = 0
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val ii = c.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = c.getInputBuffer(ii)!!
                        buf.clear()
                        val n = minOf(buf.capacity() / 2 / sound.channels * sound.channels, sound.samples.size - fed)
                        val pts = (fed / sound.channels).toLong() * 1_000_000L / sound.rate
                        if (n <= 0) {
                            c.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buf.order(ByteOrder.nativeOrder()).asShortBuffer().put(sound.samples, fed, n)
                            c.queueInputBuffer(ii, 0, n * 2, pts, 0)
                            fed += n
                        }
                    }
                }
                var eos = false
                while (true) {
                    val oi = c.dequeueOutputBuffer(info, if (inputDone) 10_000 else 0)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { outFormat = c.outputFormat; continue }
                    if (oi < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val ob = c.getOutputBuffer(oi)!!
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        packets += ByteArray(info.size).also { ob.get(it) } to info.presentationTimeUs
                    }
                    c.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { eos = true; break }
                }
                if (eos) break
            }
            val af = checkNotNull(outFormat) { "AAC 编码器没有返回格式" }
            val muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val v = muxer.addTrack(vf)
                val a = muxer.addTrack(af)
                muxer.start()
                val buf = ByteBuffer.allocate(4 shl 20)
                val vi = MediaCodec.BufferInfo()
                while (true) {
                    val len = video.readSampleData(buf, 0)
                    if (len < 0) break
                    val key = video.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                    vi.set(0, len, video.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(v, buf, vi)
                    video.advance()
                }
                for ((bytes, us) in packets) {
                    buf.clear()
                    buf.put(bytes)
                    buf.flip()
                    vi.set(0, bytes.size, us, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(a, buf, vi)
                }
                muxer.stop()
            } finally {
                runCatching { muxer.release() }
            }
            check(tmp.renameTo(clip) || (tmp.copyTo(clip, overwrite = true).exists() && tmp.delete())) {
                "无法覆盖写回 ${clip.name}"
            }
            log("H3 音轨已合入：%.1f 秒，%d Hz，%d 声道".format(sound.seconds, sound.rate, sound.channels))
            true
        } catch (e: Exception) {
            tmp.delete()
            log("H3 音轨合成失败（${e.message ?: e.javaClass.simpleName}），保留静音视频")
            false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            video.release()
        }
    }
}