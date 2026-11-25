package com.andrerinas.openheadunit.location

import org.junit.Assert.assertEquals
import org.junit.Test

class FixAgeTest {
    @Test fun `received fixes age on the monotonic clock only`() {
        assertEquals(4_000L, FixAge.sinceReceipt(10_000L, 6_000L))
        assertEquals(0L, FixAge.sinceReceipt(6_000L, 6_000L))
        assertEquals(0L, FixAge.sinceReceipt(5_000L, 6_000L))
    }

    @Test fun `cached fix uses elapsedRealtimeNanos when the HAL fills it`() {
        // 8 s ago on the boot clock; the wall clock is an hour off in either direction and must not matter.
        val nanos = 92_000L * 1_000_000L
        assertEquals(8_000L, FixAge.ofCached(100_000L, nanos, 1_000_000L, 1_000_000L - 3_600_000L))
        assertEquals(8_000L, FixAge.ofCached(100_000L, nanos, 1_000_000L, 1_000_000L + 3_600_000L))
    }

    @Test fun `unset or impossible nanos fall back to wall time, a future fix is fresh`() {
        assertEquals(5_000L, FixAge.ofCached(100_000L, 0L, 1_005_000L, 1_000_000L))
        assertEquals(5_000L, FixAge.ofCached(100_000L, 200_000L * 1_000_000L, 1_005_000L, 1_000_000L))
        assertEquals(0L, FixAge.ofCached(100_000L, 0L, 1_000_000L, 1_000_000L + 3_600_000L))
    }
}
