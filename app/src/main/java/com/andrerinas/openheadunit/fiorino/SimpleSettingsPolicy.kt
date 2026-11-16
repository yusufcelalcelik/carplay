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

    /** [diagnosticLoggingAvailable]: the "Teşhis kaydı" switch only exists when its setting does. */
    fun entries(diagnosticLoggingAvailable: Boolean): List<Entry> = buildList {
        add(Entry(WIRELESS_METHOD, Section.CONNECTION))
        add(Entry(PROJECTION_PHONE, Section.CONNECTION))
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
