package com.andrerinas.openheadunit.connection.bluetooth.usbdongle

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import com.andrerinas.openheadunit.btstack.Bytes
import com.andrerinas.openheadunit.btstack.HciTransport
import com.andrerinas.openheadunit.utils.AppLog

/**
 * HCI over the Bluetooth USB transport (Core spec Vol 4 Part B): commands as class control
 * transfers on endpoint 0, events on the interrupt IN endpoint, ACL data on the bulk pair of
 * interface 0. SCO (the isochronous alternate settings) is not used: this stack carries no audio.
 */
class UsbHciTransport(private val device: UsbDevice, private val connection: UsbDeviceConnection, private val appContext: android.content.Context? = null) : HciTransport {

    private lateinit var intf: UsbInterface
    private var epEvent: UsbEndpoint? = null
    private var epAclIn: UsbEndpoint? = null
    private var epAclOut: UsbEndpoint? = null
    @Volatile private var closed = false
    private var threads = emptyList<Thread>()

    /** Claims interface 0 (forcing the kernel off it) and finds the endpoints. Returns an error text, or null. */
    fun open(): String? {
        var found: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val c = device.getInterface(i)
            if (c.interfaceClass == UsbBtDongleIdentity.CLASS_WIRELESS && c.interfaceSubclass == 1 && c.interfaceProtocol == 1 &&
                c.alternateSetting == 0) { found = c; break }
        }
        val i0 = found ?: return "no Bluetooth HCI interface on ${device.deviceName}"
        for (e in 0 until i0.endpointCount) {
            val ep = i0.getEndpoint(e)
            when {
                ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN -> epEvent = ep
                ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN -> epAclIn = ep
                ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT -> epAclOut = ep
            }
        }
        if (epEvent == null || epAclIn == null || epAclOut == null) return "interface ${i0.id} lacks the interrupt/bulk endpoints (event=${epEvent != null}, aclIn=${epAclIn != null}, aclOut=${epAclOut != null})"
        intf = i0
        if (!connection.claimInterface(i0, true)) return "claimInterface failed (another driver holds the dongle)"
        AppLog.i("UsbBT: claimed interface ${i0.id} of ${device.deviceName}: event ep 0x%02x, ACL in 0x%02x, ACL out 0x%02x".format(
            epEvent!!.address, epAclIn!!.address, epAclOut!!.address))
        return null
    }

    override fun start(listener: HciTransport.Listener) {
        val ev = Thread({
            val buf = ByteArray(300)
            var idle = 0
            while (!closed) {
                val t0 = System.nanoTime()
                val n = connection.bulkTransfer(epEvent, buf, buf.size, 500)
                if (n > 0) { idle = 0; listener.onEvent(buf.copyOf(n)) }
                else if (n < 0 && System.nanoTime() - t0 < 50_000_000L) {
                    // Failed instantly rather than timing out: the device is probably gone.
                    if (++idle > 50) { if (!stillAttached()) { if (!closed) listener.onClosed("event endpoint keeps failing (device gone)"); return@Thread }; idle = 0; try { Thread.sleep(200) } catch (_: InterruptedException) {} }
                    try { Thread.sleep(20) } catch (_: InterruptedException) {}
                } else idle = 0
            }
        }, "usbbt-events")
        val acl = Thread({
            val buf = ByteArray(2048)
            var idle = 0
            while (!closed) {
                val t0 = System.nanoTime()
                val n = connection.bulkTransfer(epAclIn, buf, buf.size, 500)
                if (n > 0) { idle = 0; listener.onAcl(buf.copyOf(n)) }
                else if (n < 0 && System.nanoTime() - t0 < 50_000_000L) {
                    if (++idle > 50) { if (!stillAttached()) { if (!closed) listener.onClosed("ACL endpoint keeps failing (device gone)"); return@Thread }; idle = 0; try { Thread.sleep(200) } catch (_: InterruptedException) {} }
                    try { Thread.sleep(20) } catch (_: InterruptedException) {}
                } else idle = 0
            }
        }, "usbbt-acl")
        threads = listOf(ev, acl)
        threads.forEach { it.isDaemon = true; it.start() }
    }

    /** Instant read failures can be transient on this kernel; only a device that left the bus is gone. */
    private fun stillAttached(): Boolean = try {
        val m = appContext?.getSystemService(android.content.Context.USB_SERVICE) as? android.hardware.usb.UsbManager
        m == null || m.deviceList.values.any { it.deviceName == device.deviceName }
    } catch (_: Exception) { true }

    override fun sendCommand(packet: ByteArray) {
        val r = connection.controlTransfer(0x20, 0, 0, 0, packet, packet.size, 2000)
        if (r < 0) AppLog.w("UsbBT: command 0x%04x control transfer failed (%d)".format(Bytes.le16(packet, 0), r))
    }

    override fun sendAcl(packet: ByteArray) {
        val r = connection.bulkTransfer(epAclOut, packet, packet.size, 2000)
        if (r < 0) AppLog.w("UsbBT: ACL write of ${packet.size} bytes failed ($r)")
    }

    override fun close() {
        if (closed) return
        closed = true
        threads.forEach { try { it.join(700) } catch (_: InterruptedException) {} }
        try { connection.releaseInterface(intf) } catch (_: Exception) {}
        try { connection.close() } catch (_: Exception) {}
    }
}
