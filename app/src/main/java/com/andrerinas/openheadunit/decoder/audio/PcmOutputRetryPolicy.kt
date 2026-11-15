package com.andrerinas.openheadunit.decoder.audio

/**
 * Pure timing decisions for a PCM output that cannot be written to.
 *
 * Once the 1 s / 2 s / 5 s cooldown tiers were spent, the output used to park for good ("until
 * Start"). During continuous music no Start ever comes, so the sound stayed gone while the picture
 * went on, until the cable was replugged. Now the last tier keeps retrying on a slow cadence, and a
 * route that stays dead while PCM keeps arriving gets its whole output rebuilt, rarely.
 */
object PcmOutputRetryPolicy {

    /** After the cooldown tiers, retry at this cadence instead of parking forever. */
    const val EXHAUSTED_RETRY_MS = 8_000L

    /** Parked this long while PCM keeps arriving: rebuild the channel's output. */
    const val FORCE_REBUILD_AFTER_MS = 15_000L

    /** Never rebuild more often than this, so a genuine fault cannot cause a tight loop. */
    const val MIN_REBUILD_INTERVAL_MS = 20_000L

    /** PCM counts as "still arriving" if some arrived within this long. */
    const val PCM_RECENT_MS = 2_000L

    private val TIERS_MS = longArrayOf(1_000L, 2_000L, 5_000L)

    /** Tier number 1..3 for the cooldown tiers, 4 for the slow steady retry. */
    fun tier(cooldownsSoFar: Int): Int = (cooldownsSoFar + 1).coerceIn(1, TIERS_MS.size + 1)

    /** Delay before the next automatic retry after the [cooldownsSoFar]-th park. Never infinite. */
    fun retryDelayMs(cooldownsSoFar: Int): Long =
        if (cooldownsSoFar < TIERS_MS.size) TIERS_MS[cooldownsSoFar.coerceAtLeast(0)] else EXHAUSTED_RETRY_MS

    /**
     * Whether the mixer should ask for a full rebuild of the output.
     *
     * [stuckSinceMs] is when writes began failing without progress (or -1), measured only while
     * this device could render, so a loss of audio focus never accumulates here. [lastPcmMs] is the
     * last time PCM arrived (or -1). [lastRebuildMs] is the last forced rebuild (or -1).
     */
    fun shouldForceRebuild(nowMs: Long, stuckSinceMs: Long, lastPcmMs: Long, lastRebuildMs: Long): Boolean {
        if (stuckSinceMs < 0) return false
        if (nowMs - stuckSinceMs < FORCE_REBUILD_AFTER_MS) return false
        if (lastPcmMs < 0 || nowMs - lastPcmMs > PCM_RECENT_MS) return false
        return rebuildAllowed(nowMs, lastRebuildMs)
    }

    fun rebuildAllowed(nowMs: Long, lastRebuildMs: Long): Boolean =
        lastRebuildMs < 0 || nowMs - lastRebuildMs >= MIN_REBUILD_INTERVAL_MS
}
