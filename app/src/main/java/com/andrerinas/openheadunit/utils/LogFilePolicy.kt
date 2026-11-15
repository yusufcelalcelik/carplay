package com.andrerinas.openheadunit.utils

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The decisions of the on-device log store, free of Android and threads so they can be tested:
 * which stored files to delete, which still have to be copied to a flash drive, and file names.
 */
object LogFilePolicy {
    const val DIR_NAME = "FiorinoLogs"
    const val PREFIX = "fiorino_"
    const val SUFFIX = ".log"

    /** One file per process start, rotated when it reaches this size. */
    const val MAX_FILE_BYTES = 8L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 40L * 1024 * 1024
    const val MAX_FILES = 20

    /** The drive is roomier than the unit's internal storage, so it keeps more. */
    const val DRIVE_MAX_TOTAL_BYTES = 160L * 1024 * 1024
    const val DRIVE_MAX_FILES = 40

    /** Buffered data is pushed to the file at least this often... */
    const val FLUSH_INTERVAL_MS = 2_000L
    /** ...and forced to the medium (fsync) at least this often, so a power cut loses little. */
    const val FSYNC_INTERVAL_MS = 10_000L

    data class Entry(val name: String, val size: Long, val modified: Long)

    fun isLogName(name: String): Boolean = name.startsWith(PREFIX) && name.endsWith(SUFFIX)

    fun shouldRotate(writtenBytes: Long): Boolean = writtenBytes >= MAX_FILE_BYTES

    fun fsyncDue(nowMs: Long, lastSyncMs: Long): Boolean = nowMs - lastSyncMs >= FSYNC_INTERVAL_MS

    /** Oldest first: by modification time, then by name (which carries the start timestamp). */
    private val oldestFirst = compareBy<Entry>({ it.modified }, { it.name })

    /**
     * The files to delete so that at most [maxFiles] files and [maxBytes] bytes remain, oldest
     * first. [files] must not contain the file being written: the caller passes the limits already
     * reduced by that file's share.
     */
    fun selectDeletions(files: List<Entry>, maxFiles: Int, maxBytes: Long): List<Entry> {
        val sorted = files.sortedWith(oldestFirst)
        var count = sorted.size
        var total = sorted.sumOf { it.size }
        val out = ArrayList<Entry>()
        for (f in sorted) {
            if (count <= maxFiles.coerceAtLeast(0) && total <= maxBytes.coerceAtLeast(0)) break
            out.add(f)
            count--
            total -= f.size
        }
        return out
    }

    data class HandoverPlan(val toCopy: List<Entry>, val alreadyOnDrive: List<Entry>)

    /**
     * Which stored files still need copying to the drive. A file is already there when the drive
     * holds the same name at least as large: our own copies are renamed into place only once
     * complete, and live logging may since have appended to it, so a larger drive file must never
     * be overwritten by the older, shorter internal one. A smaller drive file is replaced.
     * Oldest first, so an interrupted copy leaves the newest for last.
     */
    fun planHandover(internal: List<Entry>, driveSizes: Map<String, Long>): HandoverPlan {
        val copy = ArrayList<Entry>()
        val there = ArrayList<Entry>()
        for (f in internal.sortedWith(oldestFirst)) {
            val onDrive = driveSizes[f.name]
            if (onDrive != null && onDrive >= f.size) there.add(f) else copy.add(f)
        }
        return HandoverPlan(copy, there)
    }

    /** `fiorino_yyyyMMdd_HHmmss.log`, with `_2`, `_3`... when that name is [taken]. */
    fun fileName(nowMs: Long, taken: Set<String>): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        var name = "$PREFIX$stamp$SUFFIX"
        var n = 2
        while (name in taken) name = "$PREFIX${stamp}_${n++}$SUFFIX"
        return name
    }
}
