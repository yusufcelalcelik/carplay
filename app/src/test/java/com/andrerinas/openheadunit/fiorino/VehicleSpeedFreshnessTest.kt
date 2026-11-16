package com.andrerinas.openheadunit.fiorino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VehicleSpeedFreshnessTest {
    @Test fun `a head unit clock years off does not reject the fix`() {
        // Receipt stamping never consults the fix clocks; they are only reported as skew.
        val years = 3L * 365 * 24 * 3600 * 1000
        assertEquals(years, FixPolicy.skewMs(1_000, 1_000 + years))
        assertNull(FixPolicy.skewMs(0, 10_000)) // elapsedRealtimeNanos left unset by the HAL
    }

    @Test fun `only mock and poor accuracy fixes are rejected`() {
        assertNull(FixPolicy.rejection(false, true, 49f))
        assertNull(FixPolicy.rejection(false, false, 0f))
        assertEquals(FixRejection.POOR_ACCURACY, FixPolicy.rejection(false, true, 51f))
        assertEquals(FixRejection.MOCK, FixPolicy.rejection(true, true, 5f))
    }

    @Test fun `repeated rejections are logged once per interval with a count`() {
        val l = ReasonLimiter(30_000)
        assertEquals(1, l.allow("a", 0))
        assertEquals(0, l.allow("a", 1000))
        assertEquals(0, l.allow("a", 2000))
        assertEquals(1, l.allow("b", 2000))
        assertEquals(3, l.allow("a", 30_000))
        assertEquals(0, l.allow("a", 31_000))
    }
}
