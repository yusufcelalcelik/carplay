package com.andrerinas.openheadunit.fiorino

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedVolumePolicyTest {
    private val d = SpeedBands()

    @Test fun `default band boundaries`() {
        listOf(0f to 0, 39.9f to 0, 40f to 1, 49.9f to 1, 50f to 2, 60f to 3, 70f to 4, 80f to 5, 120f to 5)
            .forEach { (kmh, want) -> assertEquals("at $kmh", want, d.boostAt(kmh)) }
    }

    @Test fun `cap limits the total`() {
        assertEquals(2, SpeedBands(maxBoost = 2).boostAt(150f))
        assertEquals(12, SpeedBands(40, 5, 3, 12).boostAt(200f))
    }

    @Test fun `two steps per band`() {
        val b = SpeedBands(stepsPerBand = 2)
        assertEquals(2, b.boostAt(40f))
        assertEquals(4, b.boostAt(50f))
        assertEquals(5, b.boostAt(60f)) // capped at 5
    }

    @Test fun `band edge is sticky downwards by 3 km per h`() {
        assertEquals(2, d.boostAt(49f, 2))
        assertEquals(2, d.boostAt(47.5f, 2))
        assertEquals(1, d.boostAt(46.9f, 2))
        assertEquals(1, d.boostAt(49f, 1)) // rising needs the real edge
        assertEquals(2, d.boostAt(50f, 1))
        assertEquals(0, d.boostAt(30f, 5)) // a big drop is not held back
        assertEquals(1, d.boostAt(40f - 4f + 3.5f, 1)) // 39.5 held in first band
        assertEquals(0, d.boostAt(36.9f, 1))
    }

    @Test fun `null and invalid speed give no boost`() {
        assertEquals(0, d.boostAt(null))
        assertEquals(0, d.boostAt(Float.NaN, 3))
        assertEquals(0, d.boostAt(-1f, 3))
        assertEquals(0, d.boostAt(300f, 3))
    }

    @Test fun `ramps one step per tick and slowing returns exactly to base`() {
        val policy = SpeedVolumePolicy()
        var cur = 10
        repeat(3) { cur = policy.next(cur, 30, 70f, d) }
        assertEquals(13, cur)
        repeat(3) { cur = policy.next(cur, 30, 70f, d) }
        assertEquals(14, cur)
        repeat(8) { cur = policy.next(cur, 30, 10f, d) }
        assertEquals(10, cur)
        assertEquals(10, policy.restored(cur))
    }

    @Test fun `manual volume key rebases while boosted`() {
        val policy = SpeedVolumePolicy()
        var cur = 10
        repeat(6) { cur = policy.next(cur, 30, 90f, d) }
        assertEquals(15, cur)
        cur = policy.next(cur + 1, 30, 90f, d) // user presses volume up: base 11
        assertEquals(16, cur)
        repeat(8) { cur = policy.next(cur, 30, 0f, d) }
        assertEquals(11, cur)
    }

    @Test fun `manual mute is preserved at any speed`() {
        val policy = SpeedVolumePolicy()
        policy.next(5, 30, 90f, d)
        assertEquals(0, policy.next(0, 30, 90f, d))
    }

    @Test fun `maximum is respected`() {
        assertEquals(15, SpeedVolumePolicy().next(15, 15, 200f, d))
    }
}
