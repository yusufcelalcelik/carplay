package com.andrerinas.openheadunit.connection.bluetooth.usbdongle

/**
 * Which USB devices are Bluetooth controllers we may drive, as opposed to phones, flash drives and
 * everything else on the bus. Pure, so the one decision that keeps this feature away from wired
 * Android Auto can be tested: it answers yes only for the standard Bluetooth HCI USB interface
 * (class 0xE0 wireless controller, subclass 0x01 RF controller, protocol 0x01 Bluetooth) or a
 * listed VID:PID, and never for a phone (class 0 / 0xFF / accessory mode).
 */
object UsbBtDongleIdentity {

    data class Interface(val usbClass: Int, val subclass: Int, val protocol: Int)

    const val CLASS_WIRELESS = 0xE0
    const val SUBCLASS_RF = 0x01
    const val PROTOCOL_BLUETOOTH = 0x01

    /** Cheap CSR/Barrot clones identify as CSR8510 and some report class 0 at device level. */
    private val KNOWN = setOf(
        0x0A12 to 0x0001,   // CSR8510 A10, the dongle this feature was built against
        0x0A5C to 0x21E8,   // Broadcom BCM20702A0
        0x0BDA to 0xB761,   // Realtek RTL8761B
        0x0BDA to 0x8771,   // Realtek RTL8761BU
    )

    private fun isHci(i: Interface) =
        i.usbClass == CLASS_WIRELESS && i.subclass == SUBCLASS_RF && i.protocol == PROTOCOL_BLUETOOTH

    fun isBluetoothController(vendorId: Int, productId: Int, deviceClass: Int, interfaces: List<Interface>): Boolean {
        // A phone in accessory mode or in any data mode never matches: it has no HCI interface.
        if (interfaces.any { isHci(it) }) return true
        if (deviceClass == CLASS_WIRELESS && interfaces.isEmpty()) return true
        return (vendorId to productId) in KNOWN && interfaces.none { it.usbClass == 0xFF && it.subclass == 0xFF }
    }
}
