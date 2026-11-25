package com.andrerinas.openheadunit.utils

import android.content.Context
import android.os.Build
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Appends the live app log to a file, one writer with a switchable target:
 *
 *  - no removable drive: [internalLogging] on writes to `filesDir/FiorinoLogs/` (app-private, no
 *    permission, always mounted, unlike the emulated /sdcard of these units),
 *  - a USB flash drive appears: the files stored on the unit are copied to the drive
 *    ([LogHandover]), the internal copies of the verified ones are deleted, then the same log
 *    continues on the drive in `<root>/FiorinoLogs/`; if the drive goes away it falls back to
 *    internal storage.
 *
 * Callers of the log never touch the disk: [LogRing.offer] only queues a line and this thread
 * drains it. A slow, full or vanished disk costs this thread, nothing else; the ring drops its
 * oldest lines. Data is flushed every [LogFilePolicy.FLUSH_INTERVAL_MS] at most and fsynced every
 * [LogFilePolicy.FSYNC_INTERVAL_MS] at most, so an ignition-off power cut loses little.
 */
object UsbLogWriter {
    private const val TICK_MS = 500L
    private const val PROBE_TICKS = 10L        // looks for a drive every 5 s
    private const val RETRY_TICKS = 60L        // retries a failed copy or open after 30 s

    /** Progress of the internal-to-drive copy, for the diagnostics banner. Called off the main thread. */
    interface HandoverListener {
        fun onProgress(text: String)
        fun onDone(folderPath: String)
        /** The copy did not finish (drive pulled, full, stopped); internal files were kept. */
        fun onAborted()
    }

    @Volatile var status: String = "Kapalı"
        private set
    @Volatile var handoverListener: HandoverListener? = null

    /** The folder the log is being written to right now (drive or internal), for the debug page. */
    @Volatile var activeDir: File? = null
        private set

    /**
     * Whether the log is also kept on internal storage while no drive is present. Set from
     * [Settings.fiorinoDiagnosticLogging] by [AutoDiagnostics]; off, only a drive is written to
     * (the manual USB switch).
     */
    @Volatile var internalLogging: Boolean = false

    @Volatile private var thread: Thread? = null

    /** Set by [requestHandover]; the loop acts on it at its next tick. */
    @Volatile private var handoverRequested = false

    /**
     * Asks the running writer to copy the logs stored on the unit to the drive now, instead of
     * waiting for the next drive probe. Returns false when the writer is not running.
     */
    fun requestHandover(): Boolean {
        if (thread == null) return false
        handoverRequested = true
        return true
    }

    val running: Boolean get() = thread != null

    @Synchronized
    fun start(context: Context) {
        if (thread != null) return
        val app = context.applicationContext ?: context
        status = "Başlatılıyor"
        // Each thread owns exactly one LogRing acquire/release pair, so a quick stop() then
        // start() can neither double-acquire nor double-release.
        LogRing.acquire()
        val t = Thread({ loop(app) }, "UsbLogWriter").apply { isDaemon = true }
        thread = t
        t.start()
    }

    /** Does not wait: the thread releases [LogRing] and sets the final status when it exits. */
    @Synchronized
    fun stop() {
        val t = thread ?: return
        thread = null
        t.interrupt()
    }

    private class Sink(val file: File, val fos: FileOutputStream, val out: BufferedWriter, val onDrive: Boolean, var written: Long) {
        var dirty = false
        var lastSyncMs = nowMs()
        fun close() {
            try { out.flush(); fos.fd.sync() } catch (_: Exception) {}
            try { out.close() } catch (_: Exception) {}
        }
    }

    private class Handover(val cancel: AtomicBoolean, val driveDir: File, val excluded: String?) {
        @Volatile var outcome: LogHandover.Outcome? = null
        @Volatile var failure = false
        lateinit var thread: Thread
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    private fun loop(context: Context) {
        val me = Thread.currentThread()
        val internalDir = File(context.filesDir, LogFilePolicy.DIR_NAME)
        var sink: Sink? = null
        var driveDir: File? = null
        var handover: Handover? = null
        var handoverDone = false
        val shown = AtomicBoolean(false)
        var seq = 0L
        var tick = 0L
        var retryAt = 0L

        fun notifyProgress(done: Int, total: Int) {
            shown.set(true)
            handoverListener?.onProgress("Kayıtlar flash belleğe aktarılıyor ($done/$total)")
        }

        fun closeSink() { sink?.close(); sink = null }

        fun abandonHandover() {
            val h = handover ?: return
            handover = null
            h.cancel.set(true)
            h.thread.interrupt()
            if (shown.getAndSet(false)) handoverListener?.onAborted()
        }

        fun dropDrive(why: String) {
            if (sink?.onDrive == true) closeSink()
            abandonHandover()
            driveDir = null
            handoverDone = false
            status = why
        }

        fun open(dir: File, onDrive: Boolean, reuse: String?): Sink? = try {
            if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("cannot create ${dir.path}")
            trim(dir, onDrive, reuse)
            val taken = LogHandover.entries(dir).map { it.name }.toSet()
            val name = reuse ?: LogFilePolicy.fileName(System.currentTimeMillis(), taken)
            val file = File(dir, name)
            val existing = if (file.exists()) file.length() else 0L
            val fos = FileOutputStream(file, true)
            val out = BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8))
            if (existing == 0L) {
                out.write("# ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} ${Build.DISPLAY}\n")
                out.flush()
            }
            activeDir = dir
            status = if (onDrive) "Yazıyor: ${dir.path}" else "Dahili belleğe yazıyor: ${dir.path}"
            Sink(file, fos, out, onDrive, existing)
        } catch (e: Exception) {
            status = (if (onDrive) "Flash açılamadı: " else "Dahili kayıt açılamadı: ") + e.message
            null
        }

        fun startHandover(dir: File) {
            // Keep logging into a fresh internal file while the older ones are copied.
            val old = sink?.takeIf { !it.onDrive }
            if (old != null) { closeSink(); sink = open(internalDir, false, null) }
            val h = Handover(AtomicBoolean(false), dir, sink?.file?.name)
            h.thread = Thread({
                try {
                    h.outcome = LogHandover.run(internalDir, dir, setOfNotNull(h.excluded),
                        cancelled = { h.cancel.get() }) { d, t -> if (!h.cancel.get()) notifyProgress(d, t) }
                } catch (t: Throwable) {
                    h.failure = true
                    h.outcome = LogHandover.Outcome(0, 0, 0, true)
                }
            }, "UsbLogHandover").apply { isDaemon = true }
            handover = h
            h.thread.start()
        }

        /** The copy of the older files is complete: move the live log across. */
        fun finishHandover(h: Handover) {
            handover = null
            val dir = h.driveDir
            val lastInternal = sink?.takeIf { !it.onDrive }?.file?.name
            closeSink()
            val outcome = try {
                LogHandover.run(internalDir, dir, emptySet(), cancelled = { me.isInterrupted }) { d, t -> notifyProgress(d, t) }
            } catch (_: Exception) { LogHandover.Outcome(0, 0, 1, true) }
            if (outcome.aborted) {
                retryAt = tick + RETRY_TICKS
                if (shown.getAndSet(false)) handoverListener?.onAborted()
                return
            }
            handoverDone = true
            // The same file continues on the drive when this process's current one was just copied.
            sink = open(dir, true, lastInternal)
            if (sink == null) { dropDrive(status); return }
            if (shown.getAndSet(false)) handoverListener?.onDone(dir.path)
        }

        try {
            while (!me.isInterrupted) {
                tick++

                // 1. Where should the log go? Look for a drive, notice one that is gone.
                if (tick % PROBE_TICKS == 1L) {
                    val d = driveDir
                    if (d != null && !d.isDirectory) {
                        dropDrive("Flash çıkarıldı, dahili belleğe dönüldü")
                    } else if (d == null) {
                        // A volume that vanishes mid-lookup must cost this probe, not the thread.
                        val found = try { findDirectory(context) } catch (_: Exception) { null }
                        if (found != null) { driveDir = found; handoverDone = false; retryAt = 0L }
                    }
                }

                // 1b. An explicit request: copy again now, provided something is left on the unit.
                if (handoverRequested) {
                    handoverRequested = false
                    val d = driveDir
                    if (d != null && handover == null) {
                        if (!handoverDone) retryAt = 0L // a failed copy is retried now, not in 30 s
                        else if (LogHandover.entries(internalDir).isNotEmpty()) {
                            handoverDone = false
                            retryAt = 0L
                        }
                    }
                }

                // 2. Drive present: copy what is stored on the unit, then switch the live log.
                val dir = driveDir
                if (dir != null && !handoverDone) {
                    val h = handover
                    if (h == null) {
                        if (tick >= retryAt) startHandover(dir)
                    } else {
                        val outcome = h.outcome
                        if (outcome != null) {
                            if (outcome.aborted) {
                                handover = null
                                retryAt = tick + RETRY_TICKS
                                if (shown.getAndSet(false)) handoverListener?.onAborted()
                            } else finishHandover(h)
                        }
                    }
                }

                // 3. No file open: open the right one.
                if (sink == null && tick >= retryAt) {
                    val d = driveDir
                    sink = when {
                        d != null && handoverDone -> open(d, true, null)
                        internalLogging -> open(internalDir, false, null)
                        else -> null
                    }
                    if (sink == null && (internalLogging || (d != null && handoverDone))) retryAt = tick + RETRY_TICKS
                    else if (sink == null && d == null) status = "Flash bellek bekleniyor"
                }

                // 4. Drain the ring into the file.
                val s = sink
                if (s != null) {
                    try {
                        val (last, lines) = LogRing.since(seq)
                        for (line in lines) {
                            s.out.write(line); s.out.write("\n")
                            s.written += line.toByteArray(Charsets.UTF_8).size + 1
                        }
                        seq = last
                        if (lines.isNotEmpty()) { s.out.flush(); s.dirty = true }
                        val now = nowMs()
                        if (s.dirty && LogFilePolicy.fsyncDue(now, s.lastSyncMs)) {
                            s.fos.fd.sync(); s.lastSyncMs = now; s.dirty = false
                        }
                        if (LogFilePolicy.shouldRotate(s.written)) closeSink()
                    } catch (e: Exception) {
                        if (s.onDrive) {
                            // The drive was pulled or filled up: back to internal storage.
                            dropDrive("Flash çıkarıldı veya dolu, dahili belleğe dönüldü")
                        } else {
                            closeSink()
                            retryAt = tick + RETRY_TICKS
                            status = "Dahili kayıt yazılamadı: ${e.message}"
                        }
                    }
                }
                Thread.sleep(TICK_MS)
            }
        } catch (_: InterruptedException) {
        } finally {
            try { closeSink() } catch (_: Exception) {}
            handover?.let { it.cancel.set(true); it.thread.interrupt() }
            LogRing.release()
            // A newer start() may already own the status; only the current thread, or none, resets it.
            synchronized(this) {
                // A thread that died on its own must not leave start() believing it still runs.
                if (thread === me) thread = null
                if (thread == null) status = "Kapalı"
            }
        }
    }

    /**
     * Makes room before a file is opened. The file about to be written is left out of the count
     * and its full growth is reserved, so the totals hold while it fills.
     */
    private fun trim(dir: File, onDrive: Boolean, keep: String?) {
        val maxFiles = if (onDrive) LogFilePolicy.DRIVE_MAX_FILES else LogFilePolicy.MAX_FILES
        val maxBytes = if (onDrive) LogFilePolicy.DRIVE_MAX_TOTAL_BYTES else LogFilePolicy.MAX_TOTAL_BYTES
        val others = LogHandover.entries(dir).filter { it.name != keep }
        for (e in LogFilePolicy.selectDeletions(others, maxFiles - 1, maxBytes - LogFilePolicy.MAX_FILE_BYTES)) {
            try { File(dir, e.name).delete() } catch (_: Exception) {}
        }
    }

    private fun findDirectory(context: Context): File? {
        val root = UsbVolumeFinder.findRoot(context) ?: return null
        val dir = File(root, LogFilePolicy.DIR_NAME)
        return if (dir.isDirectory || dir.mkdirs()) dir else null
    }
}
