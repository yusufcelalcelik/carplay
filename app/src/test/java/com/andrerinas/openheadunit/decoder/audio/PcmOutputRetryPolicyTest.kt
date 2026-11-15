package com.andrerinas.openheadunit.decoder.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmOutputRetryPolicyTest {

    @Test fun `the cooldown tiers are 1 2 and 5 seconds and then a steady 8 seconds`() {
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 8_000L, 8_000L, 8_000L),
            (0..5).map { PcmOutputRetryPolicy.retryDelayMs(it) })
        assertEquals(listOf(1, 2, 3, 4, 4), (0..4).map { PcmOutputRetryPolicy.tier(it) })
    }

    @Test fun `no retry delay is ever infinite`() {
        for (n in 0..1000) assertTrue(PcmOutputRetryPolicy.retryDelayMs(n) < 60_000L)
    }

    private fun force(now: Long, stuck: Long = 0L, pcm: Long = now - 100, last: Long = -1L) =
        PcmOutputRetryPolicy.shouldForceRebuild(now, stuck, pcm, last)

    @Test fun `parked less than 15 seconds does not rebuild`() {
        assertFalse(force(14_999L))
        assertTrue(force(15_000L))
    }

    @Test fun `no rebuild when the output is not stuck`() {
        assertFalse(PcmOutputRetryPolicy.shouldForceRebuild(60_000L, -1L, 59_900L, -1L))
    }

    @Test fun `no rebuild when PCM has stopped arriving`() {
        assertFalse(force(20_000L, pcm = 17_000L))
        assertFalse(force(20_000L, pcm = -1L))
        assertTrue(force(20_000L, pcm = 18_500L))
    }

    @Test fun `rebuilds are at least 20 seconds apart`() {
        assertFalse(force(30_000L, last = 15_000L))
        assertTrue(force(35_000L, last = 15_000L))
        assertFalse(PcmOutputRetryPolicy.rebuildAllowed(19_999L, 0L))
        assertTrue(PcmOutputRetryPolicy.rebuildAllowed(20_000L, 0L))
        assertTrue(PcmOutputRetryPolicy.rebuildAllowed(5L, -1L))
    }

    @Test fun `a permanently dead route rebuilds at most every 20 seconds`() {
        var last = -1L
        var rebuilds = 0
        var stuckSince = 0L
        var t = 0L
        while (t < 600_000L) {
            if (PcmOutputRetryPolicy.shouldForceRebuild(t, stuckSince, t - 10, last)) {
                rebuilds++
                last = t
                stuckSince = t // the mixer restarts its own clock after asking
            }
            t += 100
        }
        assertTrue("rebuilds=$rebuilds", rebuilds in 1..(600_000 / 20_000))
    }
}
