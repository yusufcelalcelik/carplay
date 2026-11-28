package com.andrerinas.openheadunit.fiorino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedStabilizerTest {
    private val gps = SpeedSource.GPS

    private fun feed(s: SpeedSmoother, values: List<Float>, startMs: Long = 0, stepMs: Long = 1000): Long {
        var t = startMs
        for (v in values) { s.accept(v, t, gps); t += stepMs }
        return t - stepMs
    }

    @Test fun `median of three picks the middle value`() {
        assertEquals(5f, SpeedSmoother.median(floatArrayOf(5f, 90f, 4f), 3), 0f)
        assertEquals(5f, SpeedSmoother.median(floatArrayOf(5f, 5f, 90f), 3), 0f)
        assertEquals(15f, SpeedSmoother.median(floatArrayOf(10f, 20f), 2), 0f)
        assertEquals(7f, SpeedSmoother.median(floatArrayOf(7f), 1), 0f)
    }

    @Test fun `a single spike fix does not reach the output`() {
        val s = SpeedSmoother()
        val t = feed(s, listOf(50f, 50f, 50f, 50f))
        s.accept(120f, t + 1000, gps) // one bad fix
        val afterSpike = s.value(t + 1000)!!
        assertTrue("spike leaked: $afterSpike", afterSpike < 52f)
        s.accept(50f, t + 2000, gps)
        assertTrue(s.value(t + 2000)!! < 52f)
    }

    @Test fun `a real change is followed and converges`() {
        val s = SpeedSmoother()
        val t = feed(s, List(10) { 30f })
        val end = feed(s, List(15) { 60f }, startMs = t + 1000)
        assertEquals(60f, s.value(end)!!, 1.5f)
    }

    @Test fun `output is monotone for a steady acceleration and never overshoots`() {
        val s = SpeedSmoother()
        var last = -1f
        for (i in 0 until 40) {
            val out = s.accept(i * 2f, i * 1000L, gps)
            assertTrue(out >= last - 0.001f)
            assertTrue(out <= i * 2f + 0.001f)
            last = out
        }
    }

    @Test fun `a dropout under five seconds holds the last value`() {
        val s = SpeedSmoother()
        val t = feed(s, List(8) { 80f })
        val held = s.value(t)!!
        assertEquals(held, s.value(t + 4900)!!, 0f)
        assertNull(s.value(t + 5100))
    }

    @Test fun `no value before the first reading`() {
        assertNull(SpeedSmoother().value(0))
    }

    @Test fun `standstill decays slowly and then snaps to zero`() {
        val s = SpeedSmoother()
        val t = feed(s, List(10) { 90f })
        s.accept(0f, t + 1000, gps); s.accept(0f, t + 2000, gps)
        val soon = s.accept(0f, t + 3000, gps)
        assertTrue("decayed too fast: $soon", soon > 40f)
        var out = soon
        var at = t + 3000
        repeat(60) { at += 1000; out = s.accept(0f, at, gps) }
        assertEquals(0f, out, 0f)
    }

    @Test fun `a long gap does not blend the old window in`() {
        val s = SpeedSmoother()
        val t = feed(s, List(5) { 100f })
        val out = s.accept(20f, t + 20_000, gps)
        assertTrue(out < 30f)
    }

    @Test fun `changing source clears the median window but keeps continuity`() {
        val s = SpeedSmoother()
        val t = feed(s, List(6) { 60f })
        val out = s.accept(61f, t + 1000, SpeedSource.CANBUS)
        assertTrue(out in 59f..62f)
    }

    @Test fun `non finite input is ignored`() {
        val s = SpeedSmoother()
        s.accept(40f, 0, gps)
        s.accept(Float.NaN, 1000, gps)
        assertEquals(40f, s.value(1000)!!, 0.001f)
    }
}

class BoostHysteresisTest {
    /** Drives [h] once per 500 ms with [speed]; returns the boost history. */
    private fun run(h: BoostHysteresis, speed: Float?, fromMs: Long, seconds: Int, desired: (Float?) -> Int): List<Int> {
        val out = ArrayList<Int>()
        var t = fromMs
        repeat(seconds * 2) { out += h.update(t, speed, desired(speed)); t += 500 }
        return out
    }

    private fun want(s: Float?) = SpeedBands(10, 15, 1, 6).boostAt(s)

    @Test fun `a boost step needs two seconds of stability`() {
        val h = BoostHysteresis()
        assertEquals(0, h.update(0, 60f, want(60f)))
        assertEquals(0, h.update(1500, 60f, want(60f)))
        assertEquals(1, h.update(2000, 60f, want(60f)))
    }

    @Test fun `at most one step per 1_5 s and one step at a time`() {
        val h = BoostHysteresis()
        val out = run(h, 90f, 0, 30) { want(it) }
        assertEquals(6, out.last())
        var prev = 0
        var lastStepIndex = -100
        out.forEachIndexed { i, b ->
            assertTrue("jumped", b - prev in 0..1)
            if (b != prev) { assertTrue("steps too close", (i - lastStepIndex) * 500 >= 1500); lastStepIndex = i }
            prev = b
        }
    }

    @Test fun `speed jitter around a step boundary does not chatter`() {
        val h = BoostHysteresis()
        run(h, 60f, 0, 20) { want(it) }
        val settled = h.boost
        var t = 20_000L
        var changes = 0
        var prev = settled
        // boundary between steps is at 7.5 km/h * odd numbers; wobble across the one near 60
        repeat(120) { i ->
            val v = if (i % 2 == 0) 54.6f else 55.4f
            val b = h.update(t, v, want(v)); t += 500
            if (b != prev) { changes++; prev = b }
        }
        assertTrue("changed $changes times", changes <= 1)
    }

    @Test fun `a short flip of the wanted value is ignored`() {
        val h = BoostHysteresis()
        run(h, 60f, 0, 20) { want(it) }
        val settled = h.boost
        // 1 s at a much higher speed (a spike that got through) then back
        var t = 20_000L
        repeat(2) { h.update(t, 95f, want(95f)); t += 500 }
        repeat(20) { assertEquals(settled, h.update(t, 60f, want(60f))); t += 500 }
    }

    @Test fun `standstill steps down slowly`() {
        val h = BoostHysteresis()
        run(h, 90f, 0, 30) { want(it) }
        assertEquals(6, h.boost)
        val out = run(h, 0f, 30_000, 10) { want(it) }
        // 10 s at standstill: stability 2 s then one step per 4 s -> at most 3 steps
        assertTrue("fell to ${out.last()}", out.last() >= 3)
        val later = run(h, 0f, 40_000, 40) { want(it) }
        assertEquals(0, later.last())
    }

    @Test fun `lost speed holds for five seconds then decays one step at a time`() {
        val h = BoostHysteresis()
        run(h, 90f, 0, 30) { want(it) }
        assertEquals(6, h.boost)
        val out = run(h, null, 30_000, 12) { want(it) }
        assertEquals(6, out[8]) // 4.5 s after the last speed it is still held
        assertTrue(out.last() in 3..5)
        val prevSteps = out.zipWithNext().count { it.first != it.second }
        assertTrue(prevSteps >= 1)
    }

    @Test fun `reset starts from zero again`() {
        val h = BoostHysteresis()
        run(h, 90f, 0, 30) { want(it) }
        h.reset()
        assertEquals(0, h.boost)
        assertNotNull(h.update(0, 90f, want(90f)))
        assertEquals(0, h.boost)
    }
}

class SpeedBandsHysteresisTest {
    private val bands = SpeedBands()

    @Test fun `wobbling around a band edge with sticky down threshold never flaps`() {
        val h = BoostHysteresis()
        var t = 0L
        repeat(40) { h.update(t, 55f, bands.boostAt(55f, h.boost)); t += 500 }
        assertEquals(2, h.boost)
        var changes = 0
        var prev = h.boost
        repeat(120) { i ->
            val v = if (i % 2 == 0) 49.2f else 50.8f
            val b = h.update(t, v, bands.boostAt(v, h.boost)); t += 500
            if (b != prev) { changes++; prev = b }
        }
        assertEquals(0, changes)
    }

    @Test fun `slowing below start returns boost to zero`() {
        val h = BoostHysteresis()
        var t = 0L
        repeat(60) { h.update(t, 90f, bands.boostAt(90f, h.boost)); t += 500 }
        assertEquals(5, h.boost)
        repeat(80) { h.update(t, 30f, bands.boostAt(30f, h.boost)); t += 500 }
        assertEquals(0, h.boost)
    }
}
