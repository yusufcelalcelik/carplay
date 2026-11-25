package com.andrerinas.openheadunit.fiorino

import com.andrerinas.openheadunit.fiorino.SimpleSettingsPolicy.Section
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleSettingsPolicyTest {
    private val full = SimpleSettingsPolicy.entries(diagnosticLoggingAvailable = true)
    private val without = SimpleSettingsPolicy.entries(diagnosticLoggingAvailable = false)

    @Test fun `ids are unique and stable`() {
        assertEquals(full.size, full.map { it.id }.toSet().size)
        assertEquals(
            listOf("wirelessMethod", "projectionPhone", "speedVolume", "speechDucking", "micTest",
                "autoQuality", "density", "diagTransfer", "diagLogging", "allSettings"),
            full.map { it.id })
    }

    @Test fun `sections come in order and each is contiguous`() {
        val order = full.map { it.section }.distinct()
        assertEquals(listOf(Section.CONNECTION, Section.SOUND, Section.DISPLAY, Section.DIAGNOSTICS, Section.MORE), order)
        assertEquals(order, full.map { it.section }.fold(mutableListOf<Section>()) { acc, s ->
            if (acc.lastOrNull() != s) acc.add(s); acc
        })
    }

    @Test fun `the page stays short`() {
        assertTrue(full.count { it.section == Section.SOUND } <= SimpleSettingsPolicy.MAX_SOUND_ENTRIES)
        assertTrue(full.count { it.section == Section.DISPLAY } <= SimpleSettingsPolicy.MAX_DISPLAY_ENTRIES)
        assertTrue(full.size <= 10)
    }

    @Test fun `the usb bluetooth row appears only with a dongle and sits in the connection section`() {
        val with = SimpleSettingsPolicy.entries(diagnosticLoggingAvailable = true, usbBluetoothDonglePresent = true)
        assertEquals(full.size + 2, with.size)
        assertEquals(Section.CONNECTION, with.single { it.id == SimpleSettingsPolicy.USB_CALLS_CARKIT }.section)
        val row = with.single { it.id == SimpleSettingsPolicy.USB_BLUETOOTH }
        assertEquals(Section.CONNECTION, row.section)
        assertFalse(full.any { it.id == SimpleSettingsPolicy.USB_BLUETOOTH })
        assertTrue(with.size <= 12)
    }

    @Test fun `all settings is the single last entry`() {
        assertEquals(SimpleSettingsPolicy.ALL_SETTINGS, full.last().id)
        assertEquals(1, full.count { it.section == Section.MORE })
    }

    @Test fun `the logging switch appears only when its setting exists`() {
        assertTrue(full.any { it.id == SimpleSettingsPolicy.DIAG_LOGGING })
        assertFalse(without.any { it.id == SimpleSettingsPolicy.DIAG_LOGGING })
        assertEquals(full.size - 1, without.size)
    }
}
