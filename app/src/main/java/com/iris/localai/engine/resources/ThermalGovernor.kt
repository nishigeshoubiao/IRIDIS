package com.iris.localai.engine.resources

import com.iris.localai.engine.*
import com.iris.localai.engine.load.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 温度限速. When the phone (battery sensor, °C) reaches the user's limit (35–50, 0 = off),
 * generation is paced: the decoding thread sleeps between tokens, so the CPU / GPU really idles and
 * heats less (a delay in the collector would not help: the engines buffer without limit).
 * The further over the limit, the slower: 10 → 6 → 4 → 2 tok/s. Released 1 °C below the limit.
 */
object ThermalGovernor {
    data class Status(
        val tempC: Float = Float.NaN,
        val limitC: Int = 0,
        val throttling: Boolean = false,
        val capTps: Int = 0,
        val pauseC: Int = 0,
        val paused: Boolean = false,
    )
    data class PauseEvent(val paused: Boolean, val tempC: Float, val thresholdC: Int, val resumeC: Int)

    const val MIN_C = 35
    const val MAX_C = 50
    const val HYSTERESIS_C = 1f

    /** 3.7.77：暂停温度（到点暂停生成，降温后续写）的范围。 */
    const val PAUSE_MIN_C = 35
    const val PAUSE_MAX_C = 55
    const val PAUSE_HYSTERESIS_C = 2f

    @Volatile var limitC: Int = 0
        private set
    @Volatile var tempC: Float = Float.NaN
        private set
    @Volatile var pauseC: Int = 0
        private set
    /** 当前是否正因温度暂停（由引擎或 :mobiinfer 服务上报）。 */
    @Volatile var paused: Boolean = false
        private set
    @Volatile private var engaged = false
    @Volatile private var lastTokenNs = 0L

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()
    private val _pauseEvents = MutableSharedFlow<PauseEvent>(extraBufferCapacity = 8)
    val pauseEvents: SharedFlow<PauseEvent> = _pauseEvents.asSharedFlow()

    /** 0 = off; anything else is clamped to [MIN_C]..[MAX_C]. */
    fun sanitize(c: Int): Int = if (c <= 0) 0 else c.coerceIn(MIN_C, MAX_C)
    fun sanitizePause(c: Int): Int = if (c <= 0) 0 else c.coerceIn(PAUSE_MIN_C, PAUSE_MAX_C)

    /** Minimum milliseconds between two tokens (0 = no limit). Pure, unit-tested. */
    fun intervalMs(tempC: Float, limitC: Int, engaged: Boolean): Long {
        if (limitC <= 0 || tempC.isNaN()) return 0L
        val over = tempC - limitC
        if (over < (if (engaged) -HYSTERESIS_C else 0f)) return 0L
        return when {
            over < 1f -> 100L   // 10 tok/s
            over < 2f -> 167L   // 6 tok/s
            over < 3f -> 250L   // 4 tok/s
            else -> 500L        // 2 tok/s
        }
    }

    fun setLimit(c: Int) { limitC = sanitize(c); refresh() }

    fun setPauseLimit(c: Int) {
        pauseC = sanitizePause(c)
        if (pauseC == 0 && paused) reportPause(false, tempC, 0)
        refresh()
    }

    fun onTemperature(c: Float) {
        tempC = c
        // a pause reported by another engine/process also ends when the reading itself is cool enough
        if (paused && pauseC > 0 && !c.isNaN() && c <= pauseC - PAUSE_HYSTERESIS_C) reportPause(false, c, pauseC)
        refresh()
    }

    /** Pure hysteresis decision for 暂停温度: pause at >= limit, resume after dropping 2°C. */
    fun shouldPause(tempC: Float, pauseC: Int, alreadyPaused: Boolean): Boolean {
        if (pauseC <= 0 || tempC.isNaN()) return false
        return if (alreadyPaused) tempC > pauseC - PAUSE_HYSTERESIS_C else tempC >= pauseC
    }

    /** Report a pause/resume transition (also used by the isolated :mobiinfer process through IPC). */
    fun reportPause(isPaused: Boolean, temp: Float, threshold: Int) {
        val was = paused
        paused = isPaused
        if (was != isPaused) {
            val resume = (threshold - PAUSE_HYSTERESIS_C.toInt()).coerceAtLeast(PAUSE_MIN_C)
            _pauseEvents.tryEmit(PauseEvent(isPaused, temp, threshold, resume))
        }
        refresh()
    }

    /**
     * Called between tokens on the decoding thread. If the battery is at/above 暂停温度, blocks
     * (without cancelling the native generation, so the KV state is kept) until it drops 2°C below,
     * then lets the same loop continue generating. Returns true when it is okay to continue.
     */
    fun awaitResume(cancelled: () -> Boolean = { false }) {
        val limit = pauseC
        if (limit <= 0 || paused) return
        val t = tempC
        if (t.isNaN() || t < limit) return
        reportPause(true, t, limit)
        try {
            while (!cancelled() && shouldPause(tempC, limit, alreadyPaused = true)) {
                try { Thread.sleep(200L) } catch (_: InterruptedException) { break }
            }
        } finally {
            if (paused) reportPause(false, tempC, limit)
        }
    }

    private fun refresh() {
        val iv = intervalMs(tempC, limitC, engaged)
        engaged = iv > 0
        _status.value = Status(tempC, limitC, engaged, if (iv > 0) (1000 / iv).toInt() else 0, pauseC, paused)
    }

    /** Call when a reply starts. */
    fun beginReply() { lastTokenNs = 0L }

    /**
     * Call on the decoding thread for every streamed piece. Sleeps (in short slices, so a stop is
     * still prompt) until the paced interval since the last piece has passed.
     */
    fun pace(cancelled: () -> Boolean = { false }) {
        val iv = intervalMs(tempC, limitC, engaged)
        if ((iv > 0) != engaged) refresh()
        if (iv > 0 && lastTokenNs != 0L) {
            val until = lastTokenNs + iv * 1_000_000L
            while (!cancelled()) {
                val left = (until - System.nanoTime()) / 1_000_000L
                if (left <= 0) break
                try { Thread.sleep(left.coerceAtMost(50L)) } catch (_: InterruptedException) { break }
            }
        }
        lastTokenNs = System.nanoTime()
    }
}
