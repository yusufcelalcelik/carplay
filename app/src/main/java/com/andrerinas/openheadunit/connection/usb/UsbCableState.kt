package com.andrerinas.openheadunit.connection.usb

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.connection.ConnectionArbiter

/**
 * Whether a cable owns, or is about to own, the connection. Wireless choosers and prompts ask this
 * so they stay out of the way of a USB session.
 */
object UsbCableState {
    /**
     * True when a USB session or connect attempt is live, a USB attempt holds the connection
     * arbiter, or a USB device usable for Android Auto ([UsbDeviceCompat.isConnectable]) is attached.
     */
    fun active(context: Context): Boolean = reason(context) != null

    /** What makes the cable active, for the log, or null when nothing does. */
    fun reason(context: Context): String? {
        val comm = try { App.provide(context).commManager } catch (_: Exception) { null }
        if (comm != null && comm.isUsbSession) return "USB session or connect in progress"
        if (ConnectionArbiter.usbClaimLive()) return "USB attempt holds the connection arbiter"
        val attached = try {
            UsbDeviceCompat.usbManager(context)?.deviceList?.values?.count { UsbDeviceCompat.isConnectable(context, it) } ?: 0
        } catch (_: Exception) { 0 }
        return if (attached > 0) "$attached connectable USB device(s) attached" else null
    }
}
