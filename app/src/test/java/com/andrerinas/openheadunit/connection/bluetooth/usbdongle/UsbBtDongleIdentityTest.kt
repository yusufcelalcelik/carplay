package com.andrerinas.openheadunit.connection.bluetooth.usbdongle

import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.UsbBtDongleIdentity.Interface
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbBtDongleIdentityTest {
    private val hci = listOf(Interface(0xE0, 1, 1), Interface(0xE0, 1, 1))

    @Test fun `a standard bluetooth hci dongle is accepted`() {
        assertTrue(UsbBtDongleIdentity.isBluetoothController(0x0A12, 0x0001, 0xE0, hci))
    }

    @Test fun `an unlisted dongle is accepted by its interface class alone`() {
        assertTrue(UsbBtDongleIdentity.isBluetoothController(0x1234, 0x5678, 0, hci))
    }

    @Test fun `a phone in a data mode is never a dongle`() {
        assertFalse(UsbBtDongleIdentity.isBluetoothController(0x2A70, 0xF003, 0, listOf(Interface(0xFF, 0xFF, 0), Interface(0xFF, 0x42, 1))))
        assertFalse(UsbBtDongleIdentity.isBluetoothController(0x18D1, 0x2D01, 0, listOf(Interface(0xFF, 0xFF, 0), Interface(0xFF, 0x42, 1))))
    }

    @Test fun `rndis tethering and mass storage are not bluetooth`() {
        assertFalse(UsbBtDongleIdentity.isBluetoothController(0x04E8, 0x6863, 0xE0, listOf(Interface(0xE0, 1, 3))))
        assertFalse(UsbBtDongleIdentity.isBluetoothController(0x0781, 0x5567, 0, listOf(Interface(8, 6, 0x50))))
    }

    @Test fun `a known id does not override a vendor specific phone interface`() {
        assertFalse(UsbBtDongleIdentity.isBluetoothController(0x0A12, 0x0001, 0, listOf(Interface(0xFF, 0xFF, 0))))
    }
}
