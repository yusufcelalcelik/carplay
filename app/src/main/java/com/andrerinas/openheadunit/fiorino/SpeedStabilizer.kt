package com.andrerinas.openheadunit.fiorino

import kotlin.math.abs
import kotlin.math.exp

/**
 * Turns the jittery raw speed (a GPS Doppler speed can jump by tens of km/h for one fix) into a
 * steady one: median of the last three readings, then a time-weighted moving average.
 *
 * - One bad reading never reaches the output: the median of three ignores a single outlier.
 * - Speeding up is followed quickly ([TAU_UP_MS]); slowing down more slowly ([TAU_DOWN_MS]) and
 *   a stop most slowly ([TAU_STANDSTILL_MS]), so the volume does not collapse at a red light.
 * - A gap in readings shorter than [HOLD_MS] keeps the last value; only a longer one yields null.
 *
 * Pure: time is passed in, nothing here touches Android. Not thread safe; the caller locks.
 */
internal class SpeedSmoother {
    private val window = FloatArray(3)
    private var count = 0
    private var smoothed = 0f
    private var lastAtMs = Long.MIN_VALUE
    private var lastSource: SpeedSource? = null
    private var has = false

    fun reset() { count = 0; has = false; lastAtMs = Long.MIN_VALUE; lastSource = null; smoothed = 0f }

    /** When the newest reading was accepted, or Long.MIN_VALUE before the first. */
    val lastReadingAtMs: Long get() = lastAtMs
    val lastReadingSource: SpeedSource? get() = lastSource

    fun accept(rawKmh: Float, nowMs: Long, source: SpeedSource?): Float {
        if (!rawKmh.isFinite()) return smoothed
        val gap = if (has) nowMs - lastAtMs else 0L
        // A different source or a long silence: its readings are not comparable with the window.
        if (has && (source != lastSource || gap > HOLD_MS)) count = 0
        if (count < window.size) window[count++] = rawKmh
        else { window[0] = window[1]; window[1] = window[2]; window[2] = rawKmh }
        val median = median(window, count)
        if (!has || gap > HOLD_MS) {
            smoothed = median
        } else {
            val dt = gap.coerceIn(0L, MAX_DT_MS).toFloat()
            val tau = when {
                median < STILL_KMH -> TAU_STANDSTILL_MS
                median < smoothed -> TAU_DOWN_MS
                else -> TAU_UP_MS
            }
            val alpha = 1f - exp(-dt / tau)
            smoothed += (median - smoothed) * alpha
        }
        if (smoothed < STILL_KMH && median < STILL_KMH) smoothed = 0f
        has = true
        lastAtMs = nowMs
        lastSource = source
        return smoothed
    }

    /** The steady speed, or null when no reading arrived for [HOLD_MS] (or ever). */
    fun value(nowMs: Long): Float? =
        if (has && nowMs - lastAtMs in 0..HOLD_MS) smoothed else null

    companion object {
        /** A dropout shorter than this holds the last value. Matches [SpeedSelection.FRESH_MS]. */
        const val HOLD_MS = 5000L
        const val STILL_KMH = 1f
        const val TAU_UP_MS = 1500f
        const val TAU_DOWN_MS = 2500f
        const val TAU_STANDSTILL_MS = 4000f
        private const val MAX_DT_MS = 5000L

        fun median(values: FloatArray, n: Int): Float = when (n) {
            0 -> 0f
            1 -> values[0]
            2 -> (values[0] + values[1]) / 2f
            else -> {
                val a = values[0]; val b = values[1]; val c = values[2]
                maxOf(minOf(a, b), minOf(maxOf(a, b), c))
            }
        }
    }
}

/**
 * Keeps the volume boost from chattering. The wanted boost (from the steady speed) only moves the
 * committed one when it has been the same for [stableMs], the speed has moved by at least
 * [minSpeedChangeKmh] from where the boost last matched, and the previous step is at least
 * [minStepIntervalMs] ago. It moves one step at a time. At a standstill it steps down slowly, and
 * when the speed is lost it holds, then decays one step at a time instead of dropping at once.
 */
internal class BoostHysteresis(
    private val stableMs: Long = STABLE_MS,
    private val minSpeedChangeKmh: Float = MIN_SPEED_CHANGE_KMH,
    private val minStepIntervalMs: Long = MIN_STEP_INTERVAL_MS,
    private val standstillStepIntervalMs: Long = STANDSTILL_STEP_INTERVAL_MS,
    private val dropoutHoldMs: Long = DROPOUT_HOLD_MS,
    private val dropoutStepIntervalMs: Long = DROPOUT_STEP_INTERVAL_MS,
) {
    private var committed = 0
    private var candidate = 0
    private var candidateSinceMs = 0L
    private var lastStepAtMs = Long.MIN_VALUE / 2
    private var anchorKmh: Float? = null
    private var lastSpeedAtMs = Long.MIN_VALUE / 2

    fun reset() {
        committed = 0; candidate = 0; candidateSinceMs = 0L
        lastStepAtMs = Long.MIN_VALUE / 2; anchorKmh = null; lastSpeedAtMs = Long.MIN_VALUE / 2
    }

    val boost: Int get() = committed

    /** @param desired the boost the steady speed asks for right now. Returns the boost to apply. */
    fun update(nowMs: Long, speedKmh: Float?, desired: Int): Int {
        if (speedKmh == null || !speedKmh.isFinite()) {
            if (committed > 0 && nowMs - lastSpeedAtMs >= dropoutHoldMs &&
                nowMs - lastStepAtMs >= dropoutStepIntervalMs) {
                committed--; lastStepAtMs = nowMs
            }
            return committed
        }
        lastSpeedAtMs = nowMs
        if (desired != candidate) { candidate = desired; candidateSinceMs = nowMs }
        if (desired == committed) { anchorKmh = speedKmh; return committed }
        val standstill = speedKmh < SpeedSmoother.STILL_KMH
        val down = desired < committed
        val interval = if (down && standstill) standstillStepIntervalMs else minStepIntervalMs
        val anchor = anchorKmh
        val moved = anchor == null || abs(speedKmh - anchor) >= minSpeedChangeKmh || (down && standstill)
        if (nowMs - candidateSinceMs >= stableMs && moved && nowMs - lastStepAtMs >= interval) {
            committed += if (down) -1 else 1
            lastStepAtMs = nowMs
        }
        return committed
    }

    companion object {
        const val STABLE_MS = 2000L
        const val MIN_SPEED_CHANGE_KMH = 1f
        const val MIN_STEP_INTERVAL_MS = 1500L
        const val STANDSTILL_STEP_INTERVAL_MS = 4000L
        const val DROPOUT_HOLD_MS = 5000L
        const val DROPOUT_STEP_INTERVAL_MS = 3000L
    }
}

/** What /status and the debug log show: the input, the output and where it came from. */
internal data class SpeedSnapshot(val rawKmh: Float?, val smoothedKmh: Float?, val source: SpeedSource?, val rawAgeMs: Long?)
