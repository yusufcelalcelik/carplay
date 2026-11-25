package com.andrerinas.openheadunit.connection.bluetooth.usbdongle

import android.app.Activity
import android.os.Bundle
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings

/**
 * Launched by Android when a USB Bluetooth controller is plugged in (the filter in
 * usb_bt_dongle_filter.xml matches only the Bluetooth HCI interface, never a phone). Being the
 * handler for the device is what lets the system grant USB permission without a dialog. It starts the
 * dongle stack when the setting is on and then finishes at once.
 */
class UsbBtDongleAttachedActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            AppLog.i("UsbBT: attach intent ${intent?.action}")
            if (Settings(this).usbBluetoothDongleEnabled) UsbBtDongleManager.ensureStarted(this)
        } catch (e: Exception) {
            AppLog.e("UsbBT: attach handling failed: ${e.message}", e)
        }
        finish()
    }
}
