package com.andrerinas.openheadunit.fiorino

/**
 * Speed bands: below [startKmh] nothing is added; at [startKmh] one band is reached, every further
 * [everyKmh] adds another. Each band adds [stepsPerBand] volume steps, capped at [maxBoost].
 */
internal data class SpeedBands(
    val startKmh: Int = DEFAULT_START_KMH,
    val everyKmh: Int = DEFAULT_EVERY_KMH,
    val stepsPerBand: Int = DEFAULT_STEPS_PER_BAND,
    val maxBoost: Int = DEFAULT_MAX_BOOST,
) {
    /**
     * @param previous the boost currently applied. It makes a band edge sticky downwards: a band is only
     * left when the speed is [DOWN_MARGIN_KMH] below its edge, so 49/50 km/h does not flap.
     */
    fun boostAt(speedKmh: Float?, previous: Int = 0): Int {
        if (speedKmh == null || !speedKmh.isFinite() || speedKmh !in 0f..250f) return 0
        val raw = raw(speedKmh)
        if (raw >= previous) return raw
        return maxOf(raw, minOf(previous, raw(speedKmh + DOWN_MARGIN_KMH)))
    }

    private fun raw(speedKmh: Float): Int {
        val start = startKmh.coerceIn(10, 100)
        val every = everyKmh.coerceIn(5, 30)
        if (speedKmh < start) return 0
        val bands = ((speedKmh - start) / every).toInt() + 1
        return (bands * stepsPerBand.coerceIn(1, 3)).coerceAtMost(maxBoost.coerceIn(1, 12))
    }

    companion object {
        const val DEFAULT_START_KMH = 40
        const val DEFAULT_EVERY_KMH = 10
        const val DEFAULT_STEPS_PER_BAND = 1
        const val DEFAULT_MAX_BOOST = 5
        const val DOWN_MARGIN_KMH = 3f
    }
}

/** Head-unit volume steps. No phone transport or AVRCP commands are used here. */
internal class SpeedVolumePolicy {
    private var base = 0
    private var lastApplied = 0
    private var offset = 0
    private var initialized = false

    fun next(current: Int, maximum: Int, speedKmh: Float?, bands: SpeedBands = SpeedBands()): Int =
        nextForBoost(current, maximum, bands.boostAt(speedKmh, offset.coerceAtLeast(0)))

    /** Same as [next] with the boost step already decided (for example by [BoostHysteresis]). */
    fun nextForBoost(current: Int, maximum: Int, boost: Int): Int {
        if (!initialized) {
            base = current
            lastApplied = current
            initialized = true
        }
        if (current != lastApplied) {
            // A volume key changes the user's base, even while compensation is active.
            base = if (current == 0) 0 else (current - offset).coerceAtLeast(1)
        }
        val target = if (base == 0) 0 else (base + boost).coerceIn(0, maximum)
        lastApplied = when {
            target > current -> current + 1
            target < current -> current - 1
            else -> current
        }.coerceIn(0, maximum)
        offset = lastApplied - base
        return lastApplied
    }

    fun restored(current: Int): Int = if (initialized && current == lastApplied) base else current
}
