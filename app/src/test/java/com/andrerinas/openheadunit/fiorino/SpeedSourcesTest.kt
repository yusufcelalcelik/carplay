package com.andrerinas.openheadunit.fiorino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedSourcesTest {
    private fun s(kmh: Float, at: Long, src: SpeedSource) = SpeedSample(kmh, at, src)

    // ~11.1 m north per 0.0001 degree of latitude
    private fun lat(metres: Double) = 41.0 + metres / 111_195.0

    @Test fun `stale samples are never picked`() {
        assertNull(SpeedSelection.pick(listOf(s(50f, 0, SpeedSource.GPS)), 5001))
        assertNotNull(SpeedSelection.pick(listOf(s(50f, 0, SpeedSource.GPS)), 5000))
        assertNull(SpeedSelection.pick(listOf(s(50f, 100, SpeedSource.GPS)), 50)) // from the future
        assertNull(SpeedSelection.pick(listOf(null, null), 10))
    }

    @Test fun `canbus beats gps beats derived`() {
        val all = listOf(s(60f, 1000, SpeedSource.GPS_DERIVED), s(61f, 1000, SpeedSource.GPS), s(62f, 900, SpeedSource.CANBUS))
        assertEquals(SpeedSource.CANBUS, SpeedSelection.pick(all, 2000)!!.source)
        assertEquals(SpeedSource.GPS, SpeedSelection.pick(all.drop(0).filter { it.source != SpeedSource.CANBUS }, 2000)!!.source)
        assertEquals(SpeedSource.GPS_DERIVED, SpeedSelection.pick(listOf(all[0]), 2000)!!.source)
    }

    @Test fun `stale canbus falls back to gps`() {
        val all = listOf(s(0f, 0, SpeedSource.CANBUS), s(40f, 9000, SpeedSource.GPS))
        assertEquals(SpeedSource.GPS, SpeedSelection.pick(all, 10_000)!!.source)
    }

    @Test fun `canbus zero yields to a clearly moving gps`() {
        val moving = listOf(s(0f, 1000, SpeedSource.CANBUS), s(40f, 1000, SpeedSource.GPS))
        assertEquals(SpeedSource.GPS, SpeedSelection.pick(moving, 2000)!!.source)
        val parked = listOf(s(0f, 1000, SpeedSource.CANBUS), s(2f, 1000, SpeedSource.GPS))
        assertEquals(SpeedSource.CANBUS, SpeedSelection.pick(parked, 2000)!!.source)
        assertEquals(SpeedSource.CANBUS, SpeedSelection.pick(listOf(s(0f, 1000, SpeedSource.CANBUS)), 2000)!!.source)
    }

    @Test fun `can speed parser accepts decimal strings only in range`() {
        assertEquals(57f, CanSpeedParser.parse("57")!!, 0f)
        assertEquals(12.5f, CanSpeedParser.parse(" 12.5 ")!!, 0f)
        assertNull(CanSpeedParser.parse(null))
        assertNull(CanSpeedParser.parse("abc"))
        assertNull(CanSpeedParser.parse("-3"))
        assertNull(CanSpeedParser.parse("300"))
        assertNull(CanSpeedParser.parse("NaN"))
    }

    @Test fun `derived speed from consecutive fixes`() {
        val d = DerivedSpeed()
        assertNull(d.onFix(lat(0.0), 29.0, 1000, 5f)) // first fix only anchors
        // 25 m in 1 s = 90 km/h
        assertEquals(90f, d.onFix(lat(25.0), 29.0, 2000, 5f)!!, 0.5f)
        assertEquals(90f, d.onFix(lat(50.0), 29.0, 3000, 5f)!!, 0.5f)
    }

    @Test fun `parked jitter reports zero`() {
        val d = DerivedSpeed()
        d.onFix(lat(0.0), 29.0, 1000, 5f)
        assertEquals(0f, d.onFix(lat(0.6), 29.0, 2000, 5f)!!, 0f)
    }

    @Test fun `poor accuracy fixes are ignored and do not move the anchor`() {
        val d = DerivedSpeed()
        d.onFix(lat(0.0), 29.0, 1000, 5f)
        assertNull(d.onFix(lat(500.0), 29.0, 2000, 80f))
        assertEquals(36f, d.onFix(lat(10.0), 29.0, 2000, 5f)!!, 0.5f) // measured against the 1000 ms anchor
    }

    @Test fun `gap over five seconds breaks the chain`() {
        val d = DerivedSpeed()
        d.onFix(lat(0.0), 29.0, 1000, 5f)
        assertNull(d.onFix(lat(100.0), 29.0, 7000, 5f))
        assertEquals(36f, d.onFix(lat(110.0), 29.0, 8000, 5f)!!, 0.5f)
    }

    @Test fun `teleport jumps are dropped and re-anchor`() {
        val d = DerivedSpeed()
        d.onFix(lat(0.0), 29.0, 1000, 5f)
        assertNull(d.onFix(lat(2000.0), 29.0, 2000, 5f)) // 7200 km/h
        assertEquals(36f, d.onFix(lat(2010.0), 29.0, 3000, 5f)!!, 0.5f)
    }

    @Test fun `implausible acceleration between steps is dropped`() {
        val d = DerivedSpeed()
        d.onFix(lat(0.0), 29.0, 1000, 5f)
        d.onFix(lat(5.0), 29.0, 2000, 5f) // 18 km/h
        assertNull(d.onFix(lat(5.0 + 60.0), 29.0, 3000, 5f)) // 216 km/h one second later
    }

    @Test fun `too-close fixes and bad coordinates yield nothing`() {
        val d = DerivedSpeed()
        d.onFix(lat(0.0), 29.0, 1000, 5f)
        assertNull(d.onFix(lat(1.0), 29.0, 1200, 5f))
        assertNull(d.onFix(Double.NaN, 29.0, 2000, 5f))
        assertNull(d.onFix(95.0, 29.0, 2000, 5f))
        assertEquals(36f, d.onFix(lat(10.0), 29.0, 2000, 5f)!!, 0.5f)
    }

    @Test fun `availability reports none only after a quiet minute`() {
        assertEquals(SpeedAvailability.ACTIVE, SpeedAvailabilityPolicy.of(true, true, 1000))
        assertEquals(SpeedAvailability.WAITING, SpeedAvailabilityPolicy.of(false, false, 59_999))
        assertEquals(SpeedAvailability.NONE, SpeedAvailabilityPolicy.of(false, false, 60_000))
        assertEquals(SpeedAvailability.WAITING, SpeedAvailabilityPolicy.of(false, true, 600_000)) // had one, lost it
        assertEquals(SpeedAvailability.WAITING, SpeedAvailabilityPolicy.of(false, false, null))
    }
}
