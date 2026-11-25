package com.andrerinas.openheadunit.location

/**
 * How old a location fix is, without trusting the head unit's wall clock (which can be an hour off in
 * either direction). A fix this app received is aged by the monotonic clock since receipt; an OS cached
 * fix by its elapsedRealtimeNanos when the HAL fills it, and by wall time only as a last resort.
 * A negative wall-clock age is skew, not staleness, and counts as fresh.
 */
internal object FixAge {
    fun sinceReceipt(nowElapsedMs: Long, receivedElapsedMs: Long): Long = (nowElapsedMs - receivedElapsedMs).coerceAtLeast(0L)

    fun ofCached(nowElapsedMs: Long, fixElapsedNanos: Long, nowWallMs: Long, fixWallMs: Long): Long {
        val sinceBoot = fixElapsedNanos / 1_000_000L
        // Some HALs leave the field 0 or on another clock: only believe a value that is in the past and recent.
        if (fixElapsedNanos > 0 && sinceBoot <= nowElapsedMs) return nowElapsedMs - sinceBoot
        return (nowWallMs - fixWallMs).coerceAtLeast(0L)
    }
}
