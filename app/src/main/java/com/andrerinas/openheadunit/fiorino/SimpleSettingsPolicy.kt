package com.andrerinas.openheadunit.fiorino

/**
 * Which entries the first, simple settings page shows, and in what order. Everything else lives
 * one tap further, behind [ALL_SETTINGS]. Pure so the choice can be tested without the views.
 */
object SimpleSettingsPolicy {
    enum class Section { CONNECTION, SOUND, DISPLAY, DIAGNOSTICS, MORE }

    data class Entry(val id: String, val section: Section)

    const val WIRELESS_METHOD = "wirelessMethod"
    const val PROJECTION_PHONE = "projectionPhone"
    const val USB_BLUETOOTH = "usbBluetooth"
    const val USB_CALLS_CARKIT = "usbCallsCarKit"
    const val SPEED_VOLUME = "speedVolume"
    const val SPEECH_DUCKING = "speechDucking"
    const val MIC_TEST = "micTest"
    const val AUTO_QUALITY = "autoQuality"
    const val DENSITY = "density"
    const val DIAG_TRANSFER = "diagTransfer"
    const val DIAG_LOGGING = "diagLogging"
    const val ALL_SETTINGS = "allSettings"

    /** At most this many volume rows and one microphone row, so the sound section stays short. */
    const val MAX_SOUND_ENTRIES = 3
    const val MAX_DISPLAY_ENTRIES = 2

    /** [usbBluetoothDonglePresent]: the "USB Bluetooth" row only exists with a dongle plugged in.
     *  [diagnosticLoggingAvailable]: the "Teşhis kaydı" switch only exists when its setting does. */
    fun entries(diagnosticLoggingAvailable: Boolean, usbBluetoothDonglePresent: Boolean = false): List<Entry> = buildList {
        add(Entry(WIRELESS_METHOD, Section.CONNECTION))
        add(Entry(PROJECTION_PHONE, Section.CONNECTION))
        // Only while a USB Bluetooth dongle is plugged in: the row is its on/off switch and status line.
        if (usbBluetoothDonglePresent) {
            add(Entry(USB_BLUETOOTH, Section.CONNECTION))
            // Whether calls stay on the unit's own Bluetooth (CAR-KIT) instead of the dongle.
            add(Entry(USB_CALLS_CARKIT, Section.CONNECTION))
        }
        add(Entry(SPEED_VOLUME, Section.SOUND))
        add(Entry(SPEECH_DUCKING, Section.SOUND))
        add(Entry(MIC_TEST, Section.SOUND))
        add(Entry(AUTO_QUALITY, Section.DISPLAY))
        add(Entry(DENSITY, Section.DISPLAY))
        add(Entry(DIAG_TRANSFER, Section.DIAGNOSTICS))
        if (diagnosticLoggingAvailable) add(Entry(DIAG_LOGGING, Section.DIAGNOSTICS))
        add(Entry(ALL_SETTINGS, Section.MORE))
    }
}
