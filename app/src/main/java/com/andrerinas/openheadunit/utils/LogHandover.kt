package com.andrerinas.openheadunit.utils

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Moves the log files stored on the unit to a flash drive. A file leaves internal storage only
 * after its copy on the drive has been written, fsynced, renamed into place and its size
 * checked; anything else (drive pulled, drive full, stopped) keeps the internal file for the
 * next time a drive shows up. Does file I/O: call from a background thread.
 */
object LogHandover {
    data class Outcome(val copied: Int, val alreadyThere: Int, val remaining: Int, val aborted: Boolean)

    fun entries(dir: File): List<LogFilePolicy.Entry> {
        val files = try { dir.listFiles() } catch (_: SecurityException) { null } ?: return emptyList()
        return files.filter { it.isFile && LogFilePolicy.isLogName(it.name) }
            .map { LogFilePolicy.Entry(it.name, it.length(), it.lastModified()) }
    }

    /**
     * Copies the files of [internalDir] that the plan says are missing from [driveDir], except
     * [exclude] (the file still being written). [progress] gets (files finished, files to do).
     */
    fun run(
        internalDir: File,
        driveDir: File,
        exclude: Set<String>,
        cancelled: () -> Boolean,
        progress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Outcome {
        val stored = entries(internalDir).filter { it.name !in exclude }
        if (stored.isEmpty()) return Outcome(0, 0, 0, false)
        val driveSizes = entries(driveDir).associate { it.name to it.size }
        val plan = LogFilePolicy.planHandover(stored, driveSizes)
        val total = plan.toCopy.size + plan.alreadyOnDrive.size
        var done = 0
        // The drive already holds these in full: only the leftover internal copy goes.
        for (e in plan.alreadyOnDrive) {
            File(internalDir, e.name).delete()
            progress(++done, total)
        }
        var copied = 0
        for (e in plan.toCopy) {
            if (cancelled() || Thread.currentThread().isInterrupted) {
                return Outcome(copied, plan.alreadyOnDrive.size, plan.toCopy.size - copied, true)
            }
            val src = File(internalDir, e.name)
            val ok = try { copyVerified(src, driveDir, cancelled) } catch (_: IOException) { false }
            if (!ok) return Outcome(copied, plan.alreadyOnDrive.size, plan.toCopy.size - copied, true)
            src.delete()
            copied++
            progress(++done, total)
        }
        return Outcome(copied, plan.alreadyOnDrive.size, 0, false)
    }

    /** True when [src] now exists in [destDir] with the same size, durably. Never leaves a half file under the final name. */
    fun copyVerified(src: File, destDir: File, cancelled: () -> Boolean = { false }): Boolean {
        val dest = File(destDir, src.name)
        val part = File(destDir, src.name + ".part")
        var bytes = 0L
        try {
            FileInputStream(src).use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        bytes += n
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            if (part.length() != bytes || bytes != src.length()) throw IOException("size mismatch")
            if (dest.exists() && !dest.delete()) throw IOException("cannot replace ${dest.name}")
            if (!part.renameTo(dest)) throw IOException("cannot rename ${part.name}")
            if (dest.length() != bytes) throw IOException("size mismatch after rename")
            dest.setLastModified(src.lastModified())
            return true
        } catch (e: IOException) {
            part.delete()
            throw e
        }
    }
}
