package com.andrerinas.openheadunit.fiorino

import com.andrerinas.openheadunit.fiorino.ClockSkewPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClockSkewTest {
    private val minute = 60_000L

    @Test fun `status text says behind or ahead only beyond a minute`() {
        assertEquals("Teyp saati 58 dk geri (GPS)", ClockSkewPolicy.statusText(58 * minute))
        assertEquals("Teyp saati 1 sa 5 dk ileri (GPS)", ClockSkewPolicy.statusText(-65 * minute))
        assertEquals("Teyp saati 1 sa geri (GPS)", ClockSkewPolicy.statusText(60 * minute))
        assertNull(ClockSkewPolicy.statusText(60_000L))
        assertNull(ClockSkewPolicy.statusText(-59_000L))
        assertNull(ClockSkewPolicy.statusText(null))
        assertEquals("Teyp saati 1 dk geri (GPS)", ClockSkewPolicy.statusText(61_000L))
    }

    @Test fun `durations are rounded to minutes`() {
        assertEquals("58 dk", ClockSkewPolicy.durationText(58 * minute + 20_000))
        assertEquals("3 gün 4 sa", ClockSkewPolicy.durationText(-(3 * 1440 + 4 * 60) * minute))
        assertEquals("2 sa", ClockSkewPolicy.durationText(2 * 60 * minute))
    }

    @Test fun `sync is attempted once, only when the unit's own gps time setting is on`() {
        assertEquals(Decision.NONE, ClockSkewPolicy.decide(30_000, false, 1))
        assertEquals(Decision.NONE, ClockSkewPolicy.decide(-60_000, false, 1))
        assertEquals(Decision.TRIGGER_UNIT_SYNC, ClockSkewPolicy.decide(58 * minute, false, 1))
        assertEquals(Decision.TRIGGER_UNIT_SYNC, ClockSkewPolicy.decide(-58 * minute, false, 1))
        assertEquals(Decision.UNIT_SYNC_OFF, ClockSkewPolicy.decide(58 * minute, false, 0))
        assertEquals(Decision.UNIT_SYNC_OFF, ClockSkewPolicy.decide(58 * minute, false, null))
        assertEquals(Decision.ALREADY_TRIED, ClockSkewPolicy.decide(58 * minute, true, 1))
    }

    @Test fun `a broken gps date is never acted upon`() {
        assertEquals(Decision.IMPLAUSIBLE, ClockSkewPolicy.decide(19L * 365 * 86_400_000, false, 1))
        assertEquals(Decision.IMPLAUSIBLE, ClockSkewPolicy.decide(-40L * 3_600_000, false, 1))
        assertEquals(Decision.TRIGGER_UNIT_SYNC, ClockSkewPolicy.decide(35L * 3_600_000, false, 1))
    }

    private fun sentence(body: String) = "$" + body + "*" + body.fold(0) { a, c -> a xor c.code }.toString(16).uppercase().padStart(2, '0')

    @Test fun `rmc sentence gives the satellite utc instant`() {
        // 2026-11-15 06:15:30 UTC
        assertEquals(1794723330000L, NmeaRmc.parseUtcMillis(sentence("GNRMC,061530,A,4101.1,N,02901.2,E,0.5,10.0,151126,,,A")))
        assertEquals(1794723330500L, NmeaRmc.parseUtcMillis(sentence("GPRMC,061530.50,A,4101.1,N,02901.2,E,0.5,10.0,151126,,,A")))
    }

    @Test fun `void fixes other sentences and impossible values give nothing`() {
        assertNull(NmeaRmc.parseUtcMillis(sentence("GPRMC,123519,V,,,,,,,230394,,")))
        assertNull(NmeaRmc.parseUtcMillis(sentence("GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,")))
        assertNull(NmeaRmc.parseUtcMillis(sentence("GPRMC,251519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W")))
        assertNull(NmeaRmc.parseUtcMillis(sentence("GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,310294,003.1,W")))
        assertNull(NmeaRmc.parseUtcMillis("\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*00"))
        assertNull(NmeaRmc.parseUtcMillis(null))
    }
}
