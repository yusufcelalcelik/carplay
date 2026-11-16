package com.andrerinas.openheadunit.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.R
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Zero-touch diagnostics for units with no adb. With [Settings.fiorinoDiagnosticLogging] on, the
 * app log is written continuously: to internal storage while no drive is present, and once a
 * removable drive is plugged in the stored files are copied to it and the log continues there
 * ([UsbLogWriter]). The drive is looked for at start and every 5 seconds, and at once when the
 * system says a volume was mounted. With the setting off nothing is written automatically.
 *
 * The firmware Bluetooth dump ([FirmwareBtDump]) never runs by itself any more: only the expert
 * action [forceDump] starts it. [transferLogsNow] copies the logs stored on the unit to the drive
 * at once.
 *
 * All file I/O runs on background threads; listeners are called on the main thread. Holds only
 * the application context.
 */
object AutoDiagnostics {
    private const val POLL_SECONDS = 5L

    sealed class State {
        object Idle : State()
        /** [dump]: the progress is the firmware dump's (the expert action), not the log copy's. */
        data class Writing(val progress: String, val dump: Boolean = false) : State()
        data class Done(val folderPath: String, val dump: Boolean = false) : State()
        data class Failed(val message: String) : State()
    }

    fun interface Listener {
        fun onStateChanged(state: State)
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val lock = Any()

    private var app: Context? = null
    private var executor: ScheduledExecutorService? = null
    private var mountReceiver: BroadcastReceiver? = null

    // Guarded by [lock].
    private var current: State = State.Idle
    private var doneAcknowledged = false
    private var dumpThread: Thread? = null
    private var transferThread: Thread? = null
    private var previouslyPresent = false
    private var currentRoot: String? = null
    private var logStartedAutomatically = false
    private var handoverShowing = false

    val state: State get() = synchronized(lock) { current }

    /** True once the current Done or Failed has been dismissed on the home screen. */
    val acknowledged: Boolean get() = synchronized(lock) { doneAcknowledged }

    /** Whether a removable drive was seen at the last check. */
    val drivePresent: Boolean get() = synchronized(lock) { previouslyPresent }

    /** Starts watching for a drive. Safe to call more than once. */
    fun start(context: Context) {
        synchronized(lock) {
            if (executor != null) return
            app = context.applicationContext ?: context
            executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "AutoDiagnostics").apply { isDaemon = true }
            }
        }
        val exec = executor ?: return
        UsbLogWriter.handoverListener = handoverListener
        exec.scheduleWithFixedDelay({ safeTick(forced = false) }, 0, POLL_SECONDS, TimeUnit.SECONDS)
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    try { exec.execute { safeTick(forced = false) } } catch (_: Exception) {}
                }
            }
            val filter = IntentFilter(Intent.ACTION_MEDIA_MOUNTED).apply { addDataScheme("file") }
            ContextCompat.registerReceiver(app!!, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            mountReceiver = receiver
        } catch (e: Exception) {
            AppLog.w("AutoDiagnostics: could not register the volume receiver: ${e.message}")
        }
    }

    /**
     * Expert action: runs the firmware Bluetooth dump now, also when a DONE marker exists.
     * Needs a drive. Nothing else starts it.
     */
    fun forceDump() {
        val exec = executor ?: return
        try { exec.execute { safeTick(forced = true) } } catch (_: Exception) {}
    }

    /**
     * Copies the log files stored on the unit to the drive now and reports through the state
     * (Writing, then Done; Failed when there is no drive). Does not wait for the next probe.
     */
    fun transferLogsNow() {
        val exec = executor ?: return
        try { exec.execute { safeTransfer() } } catch (_: Exception) {}
    }

    /** The user dismissed the Done or Failed banner. Reset when the drive goes or a dump starts. */
    fun acknowledge() {
        synchronized(lock) { doneAcknowledged = true }
        notifyListeners()
    }

    /** Delivered on the main thread: first the current state, then every change. */
    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
        val s = state
        main.post { if (listeners.contains(listener)) listener.onStateChanged(s) }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        val s = state
        main.post { for (l in listeners) l.onStateChanged(s) }
    }

    private fun setState(next: State) {
        synchronized(lock) {
            if (current == next) return
            current = next
            if (next is State.Writing) doneAcknowledged = false
            if (next is State.Idle) doneAcknowledged = false
        }
        notifyListeners()
    }

    /** Progress of the internal-to-drive log copy, shown through the same state as the dump. */
    private val handoverListener = object : UsbLogWriter.HandoverListener {
        override fun onProgress(text: String) {
            val show = synchronized(lock) { (dumpThread == null && transferThread == null).also { if (it) handoverShowing = true } }
            if (show) setState(State.Writing(text))
        }
        override fun onDone(folderPath: String) {
            val show = synchronized(lock) { dumpThread == null && handoverShowing.also { handoverShowing = false } }
            if (show) setState(State.Done(folderPath))
        }
        override fun onAborted() {
            val reset = synchronized(lock) { dumpThread == null && handoverShowing.also { handoverShowing = false } }
            if (reset) setState(State.Idle)
        }
    }

    private fun diagnosticLoggingEnabled(context: Context): Boolean =
        try { Settings(context).fiorinoDiagnosticLogging } catch (_: Exception) { false }

    private fun safeTick(forced: Boolean) {
        try {
            tick(forced)
        } catch (t: Throwable) {
            // Must not escape: an exception would cancel the periodic task for good.
            AppLog.w("AutoDiagnostics: check failed: ${t.message}")
        }
    }

    private fun tick(forced: Boolean) {
        val context = app ?: return
        val root = UsbVolumeFinder.findRoot(context)
        val present = root != null
        val rootPath = root?.path

        val wasPresent: Boolean
        val rootChanged: Boolean
        synchronized(lock) {
            wasPresent = previouslyPresent
            rootChanged = present && wasPresent && rootPath != currentRoot
            previouslyPresent = present
            currentRoot = rootPath
        }

        if (!present) {
            // The drive is gone: an unfinished dump cannot continue, and Done/Failed describe it.
            // (A "no drive" failure of the manual trigger stays until a drive shows up.)
            synchronized(lock) { dumpThread?.interrupt() }
            val s = state
            if (wasPresent && (s is State.Done || s is State.Failed)) setState(State.Idle)
        } else if (!wasPresent || rootChanged) {
            val s = state
            if (s is State.Done || s is State.Failed) setState(State.Idle)
        }

        handleLog(context)

        if (root == null) {
            if (forced) setState(State.Failed(context.getString(R.string.fiorino_diag_no_drive)))
            return
        }
        val shouldDump = synchronized(lock) {
            AutoDiagnosticsPolicy.shouldDump(drivePresent = true, running = dumpThread != null, forced = forced)
        }
        if (shouldDump) startDump(context, root)
    }

    private fun handleLog(context: Context) {
        val enabled = diagnosticLoggingEnabled(context)
        UsbLogWriter.internalLogging = enabled
        val manual = try { Settings(context).fiorinoUsbLog } catch (_: Exception) { false }
        val action = synchronized(lock) {
            AutoDiagnosticsPolicy.logAction(
                autoEnabled = enabled,
                writerRunning = UsbLogWriter.running,
                startedAutomatically = logStartedAutomatically,
                manualSwitchOn = manual
            )
        }
        when (action) {
            AutoDiagnosticsPolicy.LogAction.START -> {
                UsbLogWriter.start(context)
                synchronized(lock) { logStartedAutomatically = true }
            }
            AutoDiagnosticsPolicy.LogAction.STOP -> {
                UsbLogWriter.stop()
                synchronized(lock) { logStartedAutomatically = false }
            }
            AutoDiagnosticsPolicy.LogAction.NONE -> {}
        }
    }

    private fun startDump(context: Context, root: File) {
        val thread = Thread({
            val result = try {
                FirmwareBtDump.run(context, root) { progress -> setState(State.Writing(progress, dump = true)) }
            } catch (t: Throwable) {
                Result.failure(t)
            }
            synchronized(lock) { dumpThread = null }
            result.fold(
                onSuccess = { setState(State.Done(it.path, dump = true)) },
                onFailure = {
                    AppLog.w("AutoDiagnostics: dump failed: ${it.message}")
                    // A drive pulled mid-dump is the user's doing, not a failure to report.
                    if (drivePresent) {
                        setState(State.Failed(context.getString(R.string.fiorino_diag_failed, it.message ?: it.javaClass.simpleName)))
                    } else {
                        setState(State.Idle)
                    }
                }
            )
        }, "FirmwareBtDump")
        thread.isDaemon = true
        synchronized(lock) {
            if (dumpThread != null) return
            dumpThread = thread
        }
        setState(State.Writing(context.getString(R.string.fiorino_diag_starting), dump = true))
        thread.start()
    }

    private fun safeTransfer() {
        try {
            transfer()
        } catch (t: Throwable) {
            AppLog.w("AutoDiagnostics: log transfer failed: ${t.message}")
        }
    }

    private fun transfer() {
        val context = app ?: return
        val root = UsbVolumeFinder.findRoot(context)
        if (root == null) {
            setState(State.Failed(context.getString(R.string.fiorino_diag_no_drive)))
            return
        }
        val driveDir = File(root, LogFilePolicy.DIR_NAME)
        if (!driveDir.isDirectory && !driveDir.mkdirs()) {
            setState(State.Failed(context.getString(R.string.fiorino_log_transfer_failed)))
            return
        }
        // The running writer owns the copy (it also moves the live log); it reports through the
        // handover listener. Without a writer the stored files are copied directly.
        if (UsbLogWriter.requestHandover()) {
            // Nothing left to copy: the drive already holds everything, say so at once.
            val idle = synchronized(lock) { transferThread == null && dumpThread == null && !handoverShowing }
            val internalDir = File(context.filesDir, LogFilePolicy.DIR_NAME)
            if (idle && LogHandover.entries(internalDir).isEmpty() && state !is State.Writing) {
                setState(State.Done(driveDir.path))
            }
            return
        }
        val internalDir = File(context.filesDir, LogFilePolicy.DIR_NAME)
        val thread = Thread({
            try {
                setState(State.Writing(context.getString(R.string.fiorino_log_transfer_starting)))
                val outcome = LogHandover.run(internalDir, driveDir, emptySet(), cancelled = { false }) { d, t ->
                    setState(State.Writing(context.getString(R.string.fiorino_log_transfer_progress, d, t)))
                }
                when {
                    !outcome.aborted -> setState(State.Done(driveDir.path))
                    drivePresent -> setState(State.Failed(context.getString(R.string.fiorino_log_transfer_failed)))
                    else -> setState(State.Idle)
                }
            } catch (t: Throwable) {
                AppLog.w("AutoDiagnostics: log transfer failed: ${t.message}")
                setState(State.Failed(context.getString(R.string.fiorino_log_transfer_failed)))
            } finally {
                synchronized(lock) { transferThread = null }
            }
        }, "LogTransfer")
        thread.isDaemon = true
        synchronized(lock) {
            if (transferThread != null || dumpThread != null) return
            transferThread = thread
        }
        thread.start()
    }
}
