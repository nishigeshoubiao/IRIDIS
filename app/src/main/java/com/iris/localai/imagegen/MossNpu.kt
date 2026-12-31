package com.iris.localai.imagegen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import com.iris.localai.I18n
import com.iris.localai.R
import com.mobiinfer.demo.ImageEngine
import java.io.File

/**
 * MOSS-Image on Qualcomm Hexagon HTP, using MobiInfer's official libimagegen.so +
 * libstable-diffusion.so (sdcpp-hexagon, HTP v79+). The two host libraries and the matching
 * libggml-htp-img-v*.so skels ship inside the APK; the skels are read by adsprpcd from
 * nativeLibraryDir, so no app-private extraction is needed (same lesson as chat MobiInfer).
 *
 * Mirrors the official app's current image call site: backend `te=HTP0` makes libimagegen derive
 * params_backend=`diffusion=disk,te=HTP0,vae=cpu` (DiT streams from the model file instead of
 * being re-uploaded to the 4 GiB DSP every denoising step; FP16 DiT is ~10 GB and cannot stay
 * resident on HTP), Qwen3.5-9B TE runs on HTP0 and is released after each prompt, external
 * tokenizer.json, 64 MB capacity margin.
 */
object MossNpuNative {
    private const val TAG = "IrisMossNpu"
    const val HTP = "diffusion=HTP0,te=HTP0,vae=HTP0"
    const val NO_ARCH = "MOSS-Image NPU 需要骁龙 8 Elite 及以上（Hexagon HTP v79+）"

    @Volatile var loaded = false
        private set
    /** nativeInit failed; keep the GPU fallback usable until the app is restarted. */
    @Volatile var initFailed = false
        private set
    /** Libraries are loaded and init has not failed — safe to route a generation to NPU. */
    val ready: Boolean get() = loaded && !initFailed
    @Volatile var modelVersion = "Unknown"
        private set

    @Volatile private var engine: ImageEngine? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var tmpDir: File? = null
    @Volatile private var archArg: String = ""
    @Volatile private var adspPath: String? = null
    @Volatile private var progress: SdNative.Progress? = null
    @Volatile private var cancelled = false
    @Volatile private var errorOverride: String? = null

    /** True on HTP v79+ chips (8 Elite and newer) where the bundled image skels can run. */
    val supported: Boolean
        get() = ImageRules.sdqListed(runCatching { DeviceProbe.htpArch(DeviceProbe.socModel()) }.getOrNull())

    @Keep
    class Bridge {
        @Keep
        fun onStep(pass: Int, stage: Int, step: Int, steps: Int, elapsedMs: Double): Boolean {
            if (cancelled) return false
            // stage 2 = denoising; loading (0) / text encode (1) / VAE tiles (3) are not sampling steps.
            if (stage == 2) {
                runCatching { progress?.onStep(step, steps) }
            }
            return !cancelled
        }

        @Keep
        fun onPreview(pass: Int, step: Int, width: Int, height: Int, rgb: ByteArray) = Unit
    }

    private val bridge = Bridge()

    /** Null when ready, else why not. Only call on HTP v79+ devices; other chips use the GPU fallback. */
    @Synchronized
    fun ensureLoaded(context: Context): String? {
        if (loaded) return if (initFailed) (errorOverride?.takeIf { it.isNotBlank() } ?: "MOSS NPU init failed") else null
        if (!supported) return NO_ARCH
        appCtx = context.applicationContext
        val dir = File(context.applicationInfo.nativeLibraryDir)
        val noLib = I18n.s(R.string.imagegen_sd240_nolib)
        if (!File(dir, "libimagegen.so").isFile || !File(dir, "libstable-diffusion.so").isFile) return noLib
        return try {
            adspPath = "${dir.absolutePath};/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp"
            runCatching {
                Os.setenv("KMP_BLOCKTIME", "0", true)
                Os.setenv("OMP_WAIT_POLICY", "PASSIVE", true)
                restoreAdspPath()
            }
            // libimagegen.so NEEDED libstable-diffusion.so; load the dependency explicitly so the
            // linker resolves it from the extracted nativeLibraryDir before dlopen'ing the JNI lib.
            System.load(File(dir, "libstable-diffusion.so").absolutePath)
            System.load(File(dir, "libimagegen.so").absolutePath)
            val e = ImageEngine()
            // v0.5.13: configure runtime/log path and ADSP_LIBRARY_PATH before any HTP allocation.
            e.nativeConfigureRuntime(context.filesDir.absolutePath, context.applicationInfo.nativeLibraryDir)
            val cpuErr = runCatching { e.nativeCheckCpuSupport() }.getOrNull()
            if (!cpuErr.isNullOrBlank()) throw IllegalStateException(cpuErr)
            // Same env as MobiInfer's official ImageEngine: these matter when new_sd_ctx starts HTP.
            e.nativeSetenv("GGML_HEXAGON_HOSTBUF", "1")
            adspPath?.let { e.nativeSetenv("ADSP_LIBRARY_PATH", it) }
            e.nativeSetenv("SD_CAPACITY_MARGIN_MB", "64")
            e.nativeSetenv("GGML_HEXAGON_CONV2D", "1")
            e.nativeSetenv("SD_TE_CUT_STRIDE", "24")
            e.nativeSetenv("SD_HEXAGON_PARALLEL_LOAD", "1")
            e.nativeSetenv("SD_PROFILE_SEGMENTS", "1")
            val arch = runCatching { DeviceProbe.htpArch(DeviceProbe.socModel()) }.getOrNull()
            archArg = if (arch != null && File(dir, "libggml-htp-img-v$arch.so").isFile) "v$arch" else ""
            e.nativeSetProgressListener(bridge)
            tmpDir = File(context.cacheDir, "moss-npu").apply { mkdirs() }
            engine = e
            loaded = true
            Log.i(TAG, "loaded libimagegen (arch=${archArg.ifEmpty { "auto" }})")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "load failed", t)
            t.message ?: t.javaClass.simpleName
        }
    }

    /** libimagegen's skels live in nativeLibraryDir; SDQ's libirsd skels live in app storage, so re-point on each switch. */
    fun restoreAdspPath() {
        val p = adspPath ?: return
        val e = engine
        if (e != null) runCatching { e.nativeSetenv("ADSP_LIBRARY_PATH", p) }
        else runCatching { Os.setenv("ADSP_LIBRARY_PATH", p, true) }
    }

    fun lastError(): String = errorOverride ?: runCatching { engine?.nativeLastError() }.getOrNull().orEmpty()

    /** Initializes the native MOSS context; false + [lastError] on failure. */
    fun init(diffusion: String, llm: String, vae: String, tokenizer: String, backend: String, threads: Int = 0): Boolean {
        val e = engine ?: return false
        errorOverride = null
        val be = backend.ifBlank { HTP }
        val archNum = archArg.removePrefix("v").toIntOrNull() ?: 0
        val ramTier = runCatching {
            val mi = android.app.ActivityManager.MemoryInfo()
            appCtx?.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(mi)
            val gb = mi.totalMem / 1_000_000_000L
            when { gb >= 24 -> 5; gb >= 16 -> 4; gb >= 12 -> 3; gb >= 8 -> 2; gb >= 6 -> 1; else -> 0 }
        }.getOrDefault(0)
        val ok = runCatching {
            // 0.5.16.1: hexagonStatus=1 (READY), vmemTier=0 (auto), policyFlags=0.
            e.nativeInit(diffusion, llm, vae, tokenizer, threads, be, archNum, 1, ramTier, 0, 0)
        }.getOrElse {
            errorOverride = it.message ?: it.javaClass.simpleName
            Log.w(TAG, "nativeInit threw", it)
            false
        }
        if (!ok) {
            if (errorOverride == null) errorOverride = lastError().ifBlank { "imagegen_init failed" }
            initFailed = true
            Log.w(TAG, "init failed: $errorOverride")
            return false
        }
        initFailed = false
        modelVersion = runCatching { e.nativeModelVersion() }.getOrDefault("Unknown")
        Log.i(TAG, "model ready: $modelVersion (backend=$be, arch=${archArg.ifEmpty { "auto" }})")
        return true
    }

    fun cancel() {
        cancelled = true
    }

    fun release() {
        cancelled = true
        progress = null
        runCatching { engine?.nativeFree() }
        errorOverride = null
    }

    /** 3.7.205：同进程里 H3 pi-H3 视频要用 libimagegen，清除之前 MOSS 生图初始化失败留下的阻塞标记。 */
    fun clearInitFailureForVideo() {
        initFailed = false
        errorOverride = null
    }

    /** 3.7.110: decode a reference image into row-major RGB8, sampling huge photos down to <=1536px. */
    private fun loadInitRgb(path: String): Triple<ByteArray, Int, Int>? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1536) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeFile(path, opts) ?: return null
            try {
                val w = bmp.width; val h = bmp.height
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                val rgb = ByteArray(w * h * 3)
                var o = 0
                for (p in pixels) {
                    rgb[o++] = (p ushr 16).toByte()
                    rgb[o++] = (p ushr 8).toByte()
                    rgb[o++] = p.toByte()
                }
                Triple(rgb, w, h)
            } finally {
                bmp.recycle()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "loadInitRgb failed", t)
            null
        }
    }

    /**
     * 3.7.98: libimagegen writes a finished PNG to disk. Return that PNG directly (checking its
     * dimensions without decoding pixels) so SdCppEngine does not turn it into RGB and re-encode it.
     */
    fun generatePng(
        prompt: String, negative: String, width: Int, height: Int,
        steps: Int, cfg: Float, seed: Long, listener: SdNative.Progress?,
        initImagePath: String? = null, strength: Float = 0.75f,
    ): ByteArray? {
        val e = engine ?: return null
        val dir = tmpDir ?: return null
        errorOverride = null
        cancelled = false
        progress = listener
        val out = File(dir, "moss-${System.nanoTime()}.png")
        val nativeSeed = if (seed < 0) -1L else (seed and 0xFFFFFFFFL)
        // 3.7.110: reference image for img2img — decode once to RGB8 and hand it to the NPU wrapper.
        var initRgb: ByteArray? = null
        var initW = 0
        var initH = 0
        if (initImagePath != null) {
            val decoded = loadInitRgb(initImagePath)
            if (decoded == null) {
                progress = null
                errorOverride = "参考图读取失败"
                return null
            }
            initRgb = decoded.first; initW = decoded.second; initH = decoded.third
        }
        val used = try {
            if (initRgb != null) {
                e.nativeGenerateImg2Img(prompt, negative, width, height, steps, cfg, nativeSeed, out.absolutePath,
                    initRgb, initW, initH, strength.coerceIn(0.05f, 1f))
            } else {
                e.nativeGenerate(prompt, negative, width, height, steps, cfg, nativeSeed, out.absolutePath)
            }
        } catch (t: Throwable) {
            errorOverride = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "nativeGenerate threw", t)
            -1L
        } finally {
            progress = null
        }
        if (used < 0) {
            if (errorOverride == null) errorOverride = e.nativeLastError().ifBlank { "MOSS NPU 生成失败" }
            out.delete()
            return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(out.absolutePath, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            out.delete()
            errorOverride = "MOSS NPU 输出图片无效"
            return null
        }
        if (bounds.outWidth != width || bounds.outHeight != height) {
            val w = bounds.outWidth; val h = bounds.outHeight
            out.delete()
            errorOverride = "MOSS NPU 输出尺寸不符（${w}x${h}，期望 ${width}x${height}）"
            return null
        }
        return try {
            out.readBytes()
        } catch (t: Throwable) {
            errorOverride = t.message ?: t.javaClass.simpleName
            null
        } finally {
            out.delete()
        }
    }

    /** Returns RGB (row-major, 3 bytes/px) for SdApi consumers, or null + [lastError]. */
    fun generate(
        prompt: String, negative: String, width: Int, height: Int,
        steps: Int, cfg: Float, seed: Long, listener: SdNative.Progress?,
        initImagePath: String? = null, strength: Float = 0.75f,
    ): ByteArray? {
        val bytes = generatePng(prompt, negative, width, height, steps, cfg, seed, listener, initImagePath, strength) ?: return null
        val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        if (bmp == null || bmp.width <= 0 || bmp.height <= 0) {
            errorOverride = "MOSS NPU 输出图片解码失败"
            return null
        }
        if (bmp.width != width || bmp.height != height) {
            val w = bmp.width; val h = bmp.height
            bmp.recycle()
            errorOverride = "MOSS NPU 输出尺寸不符（${w}x${h}，期望 ${width}x${height}）"
            return null
        }
        val pixels = IntArray(width * height)
        bmp.getPixels(pixels, 0, width, 0, 0, width, height)
        bmp.recycle()
        val rgb = ByteArray(width * height * 3)
        var o = 0
        for (p in pixels) {
            rgb[o++] = (p ushr 16).toByte()
            rgb[o++] = (p ushr 8).toByte()
            rgb[o++] = p.toByte()
        }
        return rgb
    }
}

/** SdApi adapter so [SdCppEngine] can drive libimagegen with the same load/generate contract. */
object MossNpuApi : SdApi {
    override val supportsTokenizer: Boolean get() = true

    override fun lastError(): String = MossNpuNative.lastError()

    override fun load(diffusion: String, llm: String, vae: String, backend: String, threads: Int, flashAttn: Boolean): Long =
        init(diffusion, llm, vae, "", backend, threads)

    override fun loadEx(
        model: String, clipL: String, clipG: String, t5: String,
        diffusion: String, llm: String, vae: String, backend: String, threads: Int, flashAttn: Boolean,
    ): Long = init(diffusion, llm, vae, "", backend, threads)

    override fun loadEx2(
        model: String, clipL: String, clipG: String, t5: String,
        diffusion: String, llm: String, vae: String, tokenizer: String,
        backend: String, threads: Int, flashAttn: Boolean,
    ): Long = init(diffusion, llm, vae, tokenizer, backend, threads)

    private fun init(diffusion: String, llm: String, vae: String, tokenizer: String, backend: String, threads: Int): Long =
        if (MossNpuNative.init(diffusion, llm, vae, tokenizer, backend, threads)) 1L else 0L

    override fun free(handle: Long) = MossNpuNative.release()

    override fun cancel(handle: Long) = MossNpuNative.cancel()

    override fun generate(
        handle: Long, prompt: String, negative: String, width: Int, height: Int,
        steps: Int, cfg: Float, seed: Long, listener: SdNative.Progress?,
    ): ByteArray? = MossNpuNative.generate(prompt, negative, width, height, steps, cfg, seed, listener)
}