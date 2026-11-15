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
     */
    fun shouldDump(
        drivePresent: Boolean,
        doneMarkerCurrent: Boolean,
        attemptedThisProcess: Boolean,
        running: Boolean,
        forced: Boolean
    ): Boolean {
        if (!drivePresent || running) return false
        if (forced) return true
        return !doneMarkerCurrent && !attemptedThisProcess
    }

    enum class LogAction { NONE, START, STOP }

    /**
     * What the automatic USB log should do on this check. It starts when a drive appears (not on
     * every check, so the manual switch can turn it off while the drive stays in) and stops when
     * the drive goes away, but only if the automatic start is what began it and the user's own
     * switch is not on.
     */
    fun logAction(
        drivePresent: Boolean,
        previouslyPresent: Boolean,
        writerRunning: Boolean,
        startedAutomatically: Boolean,
        manualSwitchOn: Boolean
    ): LogAction = when {
        drivePresent && !previouslyPresent && !writerRunning -> LogAction.START
        !drivePresent && previouslyPresent && startedAutomatically && !manualSwitchOn -> LogAction.STOP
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
