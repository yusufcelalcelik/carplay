package com.andrerinas.openheadunit.connection.bluetooth.usbdongle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.btstack.DebugConsoleBackend
import com.andrerinas.openheadunit.utils.LogRing

/**
 * What the Bluetooth serial debug console shows of the app: the in-memory log ring, a fixed set of
 * status lines and two named actions. No shell. Another backend (the Wi-Fi debug server) can
 * implement the same [DebugConsoleBackend] later.
 */
class AppDebugConsoleBackend(private val context: Context) : DebugConsoleBackend {

    init { LogRing.acquire() }

    fun release() = LogRing.release()

    override fun status(): List<String> {
        val out = ArrayList<String>()
        out.add("build ${BuildConfig.GIT_SHA} ${BuildConfig.VERSION_NAME}")
        out.add(UsbBtDongleManager.statusLine(context))
        try {
            val comm = App.provide(context).commManager
            out.add("android auto: connected=${comm.isConnected} state=${comm.connectionState.value}")
        } catch (e: Exception) { out.add("android auto: state unavailable (${e.message})") }
        out.add("log ring: ${LogRing.since(0).second.size} lines held")
        return out
    }

    override fun tail(n: Int): List<String> {
        val lines = LogRing.since(0).second
        return if (lines.isEmpty()) listOf("(log capture started with this console; nothing logged yet)") else lines.takeLast(n)
    }

    override fun logcat(n: Int): List<String> = try {
        val p = ProcessBuilder("logcat", "-d", "-t", n.toString()).redirectErrorStream(true).start()
        val lines = p.inputStream.bufferedReader().readLines().takeLast(n)
        p.destroy(); lines
    } catch (e: Exception) { listOf("logcat unavailable: ${e.message}") }

    override fun actions() = listOf("wake", "restart-bt")

    override fun action(name: String): String = when (name) {
        "wake" -> { UsbBtDongleManager.wake(); "dialling the phone" }
        "restart-bt" -> { UsbBtDongleManager.stop("console request"); UsbBtDongleManager.ensureStarted(context); "dongle stack restarted; this console will drop" }
        else -> "unknown action"
    }

    override fun subscribe(sink: (String) -> Unit): () -> Unit {
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val t = Thread({
            var seq = LogRing.since(0).first
            while (running.get()) {
                try { Thread.sleep(400) } catch (_: InterruptedException) { return@Thread }
                val (latest, lines) = LogRing.since(seq)
                seq = latest
                lines.forEach { if (running.get()) sink(it) }
            }
        }, "bt-console-follow")
        t.isDaemon = true; t.start()
        return { running.set(false); t.interrupt() }
    }
}
