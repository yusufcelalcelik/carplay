package com.andrerinas.openheadunit.fiorino

/**
 * Some ROMs reflect amplifier commands into the knob setting, others leave the knob untouched.
 *
 * The amplifier level itself cannot be read back, and the unit's own software (MTCManager) sends the knob level
 * to the amplifier again on its own occasions: an audio source change, a call, a navigation prompt, an unmute.
 * That silently undoes the boost while the step remembered here still says it is applied, so the boost would
 * never come back. A boost above the knob is therefore sent again every [REASSERT_MS] while it stands.
 */
internal class MicrontekVolumePolicy {
    private var base: Int? = null
    private var observed: Int? = null
    private var commanded: Int? = null
    private var lastWriteMs: Long? = null

    /** The step last sent to the amplifier while it still stands, for logging. */
    val commandedStep: Int? get() = commanded

    /**
     * @param nowMs the caller's monotonic clock; null skips the periodic re-send (older callers and tests).
     * @return the step to send now, or null when nothing needs sending.
     */
    fun next(reading: MicrontekVolume.Reading, maximum: Int, boost: Int, nowMs: Long? = null): Int? {
        if (reading.muted || reading.step == 0 || base == null ||
            (reading.step != observed && reading.step != commanded)) {
            base = reading.step
            commanded = null
            lastWriteMs = null
        }
        observed = reading.step
        if (reading.muted || reading.step == 0) return null
        val current = commanded ?: reading.step
        val target = (requireNotNull(base) + boost).coerceAtMost(maximum)
        if (current != target) return current + target.compareTo(current)
        return reassertDue(reading, nowMs)
    }

    /** The standing boost again, if the amplifier may have been put back on the knob since the last send. */
    private fun reassertDue(reading: MicrontekVolume.Reading, nowMs: Long?): Int? {
        val step = commanded ?: return null
        val last = lastWriteMs ?: return null
        if (nowMs == null || step == reading.step) return null
        return if (nowMs - last >= REASSERT_MS) step else null
    }

    fun applied(step: Int, nowMs: Long? = null) {
        commanded = step
        lastWriteMs = nowMs
    }

    fun restore(reading: MicrontekVolume.Reading): Int? = base?.takeIf {
        !reading.muted && commanded != null && commanded != it &&
            (reading.step == observed || reading.step == commanded)
    }

    companion object {
        /** Long enough to cost nothing, short enough that a lost boost is back within a few seconds. */
        const val REASSERT_MS = 3_000L
    }
}
