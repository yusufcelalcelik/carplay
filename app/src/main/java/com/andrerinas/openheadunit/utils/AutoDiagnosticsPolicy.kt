package com.andrerinas.openheadunit.utils

import java.io.File

/** The decisions of [AutoDiagnostics], free of Android and threads so they can be tested. */
object AutoDiagnosticsPolicy {
    /**
     * Whether a firmware dump should start now.
     *
     * Never without a drive and never while one is running. A forced dump (the settings button)
     * runs even when a DONE marker exists or an automatic attempt was already made. An automatic
     * one needs no up-to-date DONE marker ([doneMarkerCurrent], see [isCurrent]) and no earlier
     * attempt in this process, so a failing dump cannot loop: the retry is the next app start.
     * [automaticEnabled] is the diagnostic-logging setting: off, only a forced dump runs.
     */
    fun shouldDump(
        drivePresent: Boolean,
        doneMarkerCurrent: Boolean,
        attemptedThisProcess: Boolean,
        running: Boolean,
        forced: Boolean,
        automaticEnabled: Boolean = true
    ): Boolean {
        if (!drivePresent || running) return false
        if (forced) return true
        return automaticEnabled && !doneMarkerCurrent && !attemptedThisProcess
    }

    enum class LogAction { NONE, START, STOP }

    /**
     * What the automatic log writer should do on this check. With diagnostic logging on it runs
     * from the first check on (internal storage without a drive, the drive when there is one), so
     * it starts whenever it is not running. It stops again when the setting is turned off, but
     * only if the automatic start is what began it and the user's own USB switch is not on.
     */
    fun logAction(
        autoEnabled: Boolean,
        writerRunning: Boolean,
        startedAutomatically: Boolean,
        manualSwitchOn: Boolean
    ): LogAction = when {
        autoEnabled && !writerRunning -> LogAction.START
        !autoEnabled && writerRunning && startedAutomatically && !manualSwitchOn -> LogAction.STOP
        else -> LogAction.NONE
    }

    /**
     * Whether the newest marker on the drive is as new as this app's dump format. [markerVersion] is
     * null when there is no marker, 0 for an unversioned (older) one, otherwise the number in it.
     */
    fun isCurrent(markerVersion: Int?): Boolean =
        markerVersion != null && markerVersion >= FirmwareBtDump.FORMAT_VERSION

    /** The format version in the DONE marker of [dumpDir]: 0 when it is empty or has no number. */
    fun doneVersion(dumpDir: File): Int = try {
        FirmwareBtDump.parseDoneVersion(File(dumpDir, FirmwareBtDump.DONE_NAME).readText()) ?: 0
    } catch (_: Exception) { 0 }

    /** The newest `btdump_*` folder under [logsDir] that holds a DONE marker, or null. */
    fun latestDoneDump(logsDir: File): File? {
        val dirs = try { logsDir.listFiles() } catch (_: SecurityException) { null } ?: return null
        return dirs
            .filter { it.isDirectory && it.name.startsWith(FirmwareBtDump.DUMP_PREFIX) &&
                File(it, FirmwareBtDump.DONE_NAME).isFile }
            .maxByOrNull { it.name }
    }
}
