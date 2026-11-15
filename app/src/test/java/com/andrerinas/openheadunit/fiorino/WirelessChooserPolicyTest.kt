package com.andrerinas.openheadunit.fiorino

import com.andrerinas.openheadunit.fiorino.WirelessChooserPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WirelessChooserPolicyTest {
    private fun decide(
        count: Int, remembered: Boolean = false, usb: Boolean = false, explicit: Boolean = false
    ) = WirelessChooserPolicy.decide(count, remembered, usb, explicit)

    @Test fun `zero candidates keeps the chooser`() {
        assertEquals(Decision.SHOW, decide(0))
    }

    @Test fun `exactly one candidate is selected silently`() {
        assertEquals(Decision.AUTO_SINGLE, decide(1))
        assertEquals(Decision.AUTO_SINGLE, decide(1, remembered = true))
    }

    @Test fun `several candidates with a remembered one in the list use it silently`() {
        assertEquals(Decision.AUTO_REMEMBERED, decide(2, remembered = true))
        assertEquals(Decision.AUTO_REMEMBERED, decide(5, remembered = true))
    }

    @Test fun `several candidates without a remembered one in the list ask`() {
        assertEquals(Decision.SHOW, decide(2))
        assertEquals(Decision.SHOW, decide(3, remembered = false))
    }

    @Test fun `a cable suppresses every automatic chooser`() {
        for (count in 0..4) for (remembered in listOf(false, true)) {
            assertEquals("count=$count remembered=$remembered", Decision.SUPPRESS_USB, decide(count, remembered, usb = true))
        }
    }

    @Test fun `an explicit request always shows, with one phone and on a cable`() {
        for (count in 0..4) for (remembered in listOf(false, true)) for (usb in listOf(false, true)) {
            assertEquals(Decision.SHOW, decide(count, remembered, usb, explicit = true))
        }
    }

    @Test fun `remembered phone is matched case-insensitively in preference order`() {
        val list = listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02")
        assertEquals("AA:BB:CC:DD:EE:02", WirelessChooserPolicy.rememberedAmong(list, "aa:bb:cc:dd:ee:02", "AA:BB:CC:DD:EE:01"))
        assertEquals("AA:BB:CC:DD:EE:01", WirelessChooserPolicy.rememberedAmong(list, "", "aa:bb:cc:dd:ee:01"))
        assertNull(WirelessChooserPolicy.rememberedAmong(list, "", "11:22:33:44:55:66"))
        assertNull(WirelessChooserPolicy.rememberedAmong(emptyList(), "AA:BB:CC:DD:EE:01"))
    }
}
