package com.andrerinas.openheadunit.fiorino

import com.andrerinas.openheadunit.connection.usb.UsbDeviceIdentityPolicy.Device
import com.andrerinas.openheadunit.connection.usb.UsbDeviceIdentityPolicy.Interface
import com.andrerinas.openheadunit.connection.usb.UsbManifestFilter
import com.yusufcelik.carplaylab.CarPlayWiredPolicy
import org.junit.Assert.*
import org.junit.Test

class WiredCarPlayRoutingTest {
    private val iphone = Device(0x05AC, 0x12A8, 0x00, listOf(Interface(6, 1, 1), Interface(255, 254, 2)))
    private val baseusDongle = Device(0x0A12, 0x0001, 0xE0, listOf(Interface(224, 1, 1)))

    @Test fun `Android offers the app an iPhone by vendor`() = assertTrue(UsbManifestFilter.matches(Device(0x05AC, 0x12A8, 0x00, emptyList())))
    @Test fun `the dongle filter does not match an iPhone and the Android filter does not match the dongle`() {
        assertFalse(iphone.interfaces.any { it.ifaceClass == 224 })
        assertFalse(UsbManifestFilter.matches(baseusDongle))
    }
    @Test fun `an iPhone routes to wired CarPlay and the Baseus dongle does not`() {
        fun route(d: Device) = CarPlayWiredPolicy.route(d.vendorId, d.productId, true, 25, false, d.interfaces.map { it.ifaceClass })
        assertEquals(CarPlayWiredPolicy.Route.START, route(iphone))
        assertEquals(CarPlayWiredPolicy.Route.NOT_IPHONE, route(baseusDongle))
    }
}
