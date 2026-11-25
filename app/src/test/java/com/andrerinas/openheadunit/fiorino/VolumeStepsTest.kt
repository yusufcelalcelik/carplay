package com.andrerinas.openheadunit.fiorino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeStepsTest {
    @Test fun `absolute and relative requests are clamped to the knob range`() {
        assertEquals(12, VolumeSteps.target(5, 30, 12, null))
        assertEquals(30, VolumeSteps.target(5, 30, 99, null))
        assertEquals(0, VolumeSteps.target(5, 30, -4, null))
        assertEquals(6, VolumeSteps.target(5, 30, null, +1))
        assertEquals(0, VolumeSteps.target(0, 30, null, -1))
        assertEquals(30, VolumeSteps.target(30, 30, null, +1))
        assertNull(VolumeSteps.target(5, 30, null, null))
    }

    @Test fun `probe line names path max step and mute`() {
        assertEquals("Fiorino volume probe: path=MICRONTEK max=30 step=12 muted=false (carservice maxKey='cfg_maxvolume=')",
            VolumeSteps.probeLine(VolumePath.MICRONTEK, 30, 12, false, "carservice maxKey='cfg_maxvolume='"))
        assertEquals("Fiorino volume probe: path=ANDROID max=15 step=7 muted=? (Microntek unavailable: no binder service 'carservice')",
            VolumeSteps.probeLine(VolumePath.ANDROID, 15, 7, null, "Microntek unavailable: no binder service 'carservice'"))
        assertEquals("Fiorino volume probe: path=NONE max=? step=? muted=?", VolumeSteps.probeLine(VolumePath.NONE, null, null, null, ""))
    }

    @Test fun `amplifier scale equals MicrontekServiceBase fl for the whole range`() {
        // fl(step, max): pct = step*100/max; pct<20 -> pct*3/2; pct<50 -> pct+10; else pct*4/5+20 (float, truncated)
        val max = 30
        for (step in 0..max) {
            val pct = step * 100f / max
            val expected = (if (pct < 20f) pct * 3f / 2f else if (pct < 50f) pct + 10f else pct * 4f / 5f + 20f).toInt()
            assertEquals("step $step", expected, MicrontekVolume.amplifierLevel(step, max))
        }
        assertEquals(0, MicrontekVolume.amplifierLevel(0, 30))
        assertEquals(100, MicrontekVolume.amplifierLevel(30, 30))
        assertTrue((0..30).map { MicrontekVolume.amplifierLevel(it, 30) }.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test fun `mute answers parse strictly`() {
        assertEquals(true, MicrontekVolume.parseBoolean("true"))
        assertEquals(false, MicrontekVolume.parseBoolean(" false\n"))
        assertEquals(true, MicrontekVolume.parseBoolean("1"))
        assertNull(MicrontekVolume.parseBoolean(""))
        assertNull(MicrontekVolume.parseBoolean(null))
        assertNull(MicrontekVolume.parseBoolean("maybe"))
    }

    @Test fun `the key spelling with equals sign is tried first`() {
        assertEquals("cfg_maxvolume=", MicrontekVolume.MAX_KEYS.first())
        assertEquals("av_mute=", MicrontekVolume.MUTE_KEYS.first())
        assertTrue(MicrontekVolume.MAX_KEYS.contains("cfg_maxvolume"))
    }
}
