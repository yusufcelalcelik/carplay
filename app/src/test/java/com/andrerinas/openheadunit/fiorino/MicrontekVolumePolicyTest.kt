package com.andrerinas.openheadunit.fiorino

import com.andrerinas.openheadunit.fiorino.MicrontekVolume.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MicrontekVolumePolicyTest {
    @Test fun `knob and mirrored amplifier steps do not stack the boost`() {
        val policy = MicrontekVolumePolicy()
        assertEquals(9, policy.next(Reading(8, false), 30, 3))
        policy.applied(9)
        assertEquals(10, policy.next(Reading(8, false), 30, 3))
        policy.applied(10)
        assertEquals(11, policy.next(Reading(10, false), 30, 3))
        policy.applied(11)
        assertNull(policy.next(Reading(11, false), 30, 3))
        assertEquals(8, policy.restore(Reading(11, false)))
    }

    @Test fun `manual knob change and mute override an automatic command`() {
        val policy = MicrontekVolumePolicy()
        policy.next(Reading(8, false), 30, 3)
        policy.applied(9)
        assertNull(policy.restore(Reading(4, false)))
        assertEquals(5, policy.next(Reading(4, false), 30, 3))
        policy.applied(5)
        assertNull(policy.next(Reading(4, true), 30, 3))
        assertNull(policy.restore(Reading(4, true)))
    }

    @Test fun `amplifier scale matches MTCD and clamps via logical volume maximum`() {
        assertEquals(25, MicrontekVolume.amplifierLevel(5, 30))
        assertEquals(50, MicrontekVolume.amplifierLevel(12, 30))
        assertEquals(100, MicrontekVolume.amplifierLevel(30, 30))
        val policy = MicrontekVolumePolicy()
        assertNull(policy.next(Reading(30, false), 30, 6))
    }

    // MTCB firmware: the knob key av_volume= is only written by the unit itself, never by our amplifier commands.
    @Test fun `knob turned while boost is applied becomes the new base and is never fought`() {
        val policy = MicrontekVolumePolicy()
        assertEquals(9, policy.next(Reading(8, false), 30, 3)); policy.applied(9)
        assertEquals(10, policy.next(Reading(8, false), 30, 3)); policy.applied(10)
        assertEquals(11, policy.next(Reading(8, false), 30, 3)); policy.applied(11)
        // The driver turns the knob up to 14 (the unit sets the amplifier itself, our boost is gone).
        assertEquals(15, policy.next(Reading(14, false), 30, 3)); policy.applied(15)
        assertEquals(16, policy.next(Reading(14, false), 30, 3)); policy.applied(16)
        assertEquals(17, policy.next(Reading(14, false), 30, 3)); policy.applied(17)
        assertNull(policy.next(Reading(14, false), 30, 3))
        // Back to standstill: the boost winds down to the new knob position and stops there.
        assertEquals(16, policy.next(Reading(14, false), 30, 0)); policy.applied(16)
        assertEquals(15, policy.next(Reading(14, false), 30, 0)); policy.applied(15)
        assertEquals(14, policy.next(Reading(14, false), 30, 0)); policy.applied(14)
        assertNull(policy.next(Reading(14, false), 30, 0))
        assertNull(policy.restore(Reading(14, false)))
    }

    @Test fun `stopping restores the user's knob position and not an older one`() {
        val policy = MicrontekVolumePolicy()
        policy.next(Reading(8, false), 30, 3); policy.applied(9)
        policy.next(Reading(8, false), 30, 3); policy.applied(10)
        assertEquals(8, policy.restore(Reading(8, false)))
        // The knob moved to 12 during the boost: nothing is restored over the user's choice.
        policy.next(Reading(12, false), 30, 3)
        assertNull(policy.restore(Reading(12, false)))
    }

    @Test fun `a muted unit is left alone and its base follows the knob`() {
        val policy = MicrontekVolumePolicy()
        assertNull(policy.next(Reading(8, true), 30, 3))
        assertNull(policy.restore(Reading(8, true)))
        assertEquals(9, policy.next(Reading(8, false), 30, 3))
    }
}
