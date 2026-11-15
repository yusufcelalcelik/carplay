package com.andrerinas.openheadunit.aap

/**
 * How evenly the phone's video arrives, and how deep the video thread's backlog is.
 *
 * `VideoDecoder`'s throughput line says how many frames were fed and rendered, not whether they
 * came in steadily or in bursts, and not whether the transport was holding them back. This is the
 * missing half, reported every [WINDOW_MS] like that line: the 95th percentile and the maximum gap
 * between complete video messages (frames, not fragments), the backlog now and at its peak, and
 * how many messages the transport has shed.
 *
 * Pure and clock-free, and driven from the transport's read thread only, so it needs no locking.
 * Allocation-free per message: the gaps go into a fixed array of 1 ms buckets, the last one
 * open-ended, and the percentile is read off it once per window.
 */
class VideoArrivalMonitor(private val windowMs: Long = WINDOW_MS) {

    private val buckets = IntArray(BUCKETS)
    private var gaps = 0
    private var maxGapMs = 0L
    private var lastArrivalMs = -1L
    private var started = false
    private var windowStartMs = 0L
    private var peakQueue = 0
    private var shedAtWindowStart = -1L

    /**
     * Feed one inbound message of any channel; only a [completeVideoMessage] enters the gaps.
     * [tookMs] is how long its dispatch held the thread, so the arrival is [nowMs] minus that.
     * Returns a report once per window, otherwise null.
     */
    fun onMessage(
        completeVideoMessage: Boolean,
        tookMs: Long,
        nowMs: Long,
        queueDepth: Int,
        shedTotal: Long
    ): Report? {
        if (!started) {
            started = true
            windowStartMs = nowMs
        }
        if (shedAtWindowStart < 0L) shedAtWindowStart = shedTotal
        if (queueDepth > peakQueue) peakQueue = queueDepth
        if (completeVideoMessage) {
            val arrivedMs = nowMs - (if (tookMs > 0L) tookMs else 0L)
            if (lastArrivalMs >= 0L) {
                val gap = (arrivedMs - lastArrivalMs).coerceAtLeast(0L)
                buckets[if (gap >= BUCKETS) BUCKETS - 1 else gap.toInt()]++
                gaps++
                if (gap > maxGapMs) maxGapMs = gap
            }
            lastArrivalMs = arrivedMs
        }
        val elapsed = nowMs - windowStartMs
        if (elapsed < windowMs) return null

        val report = Report(
            windowMs = elapsed,
            gapCount = gaps,
            gapP95Ms = percentile95(),
            gapMaxMs = maxGapMs,
            queueNow = queueDepth,
            queuePeak = peakQueue,
            shedInWindow = (shedTotal - shedAtWindowStart).coerceAtLeast(0L),
            shedTotal = shedTotal
        )
        windowStartMs = nowMs
        java.util.Arrays.fill(buckets, 0)
        gaps = 0
        maxGapMs = 0L
        peakQueue = 0
        shedAtWindowStart = shedTotal
        return report
    }

    /** The smallest gap in ms that at least 95% of the window's gaps do not exceed. */
    private fun percentile95(): Long {
        if (gaps == 0) return 0L
        val target = (gaps * 95L + 99L) / 100L
        var seen = 0L
        for (i in buckets.indices) {
            seen += buckets[i]
            if (seen >= target) return if (i == BUCKETS - 1) maxGapMs else i.toLong()
        }
        return maxGapMs
    }

    fun reset() {
        java.util.Arrays.fill(buckets, 0)
        gaps = 0
        maxGapMs = 0L
        lastArrivalMs = -1L
        started = false
        peakQueue = 0
        shedAtWindowStart = -1L
    }

    data class Report(
        val windowMs: Long,
        val gapCount: Int,
        val gapP95Ms: Long,
        val gapMaxMs: Long,
        val queueNow: Int,
        val queuePeak: Int,
        val shedInWindow: Long,
        val shedTotal: Long
    ) {
        override fun toString(): String =
            "video arrival over ${windowMs}ms: gaps=$gapCount p95=${gapP95Ms}ms max=${gapMaxMs}ms, " +
                "videoQueue now=$queueNow peak=$queuePeak, videoShed=$shedInWindow (total $shedTotal)"
    }

    companion object {
        /** The cadence of `VideoDecoder`'s throughput line. */
        const val WINDOW_MS = 5000L
        private const val BUCKETS = 513
    }
}
