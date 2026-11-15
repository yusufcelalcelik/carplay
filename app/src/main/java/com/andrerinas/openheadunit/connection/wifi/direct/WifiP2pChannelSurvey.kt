package com.andrerinas.openheadunit.connection.wifi.direct

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.utils.AppLog

/** What the Wi-Fi Direct operating channel of this process run is, for the session log line. */
object WifiP2pOperatingChannelRecord {
    /** Channel number asked for by the last bring-up, 0 when none was. */
    @Volatile var requestedChannel: Int = 0
    /** Frequency the group was read back on, 0 when unknown (the platform does not say below API 29). */
    @Volatile var groupFrequencyMhz: Int = 0

    fun describe(): String = when {
        groupFrequencyMhz > 0 -> "$groupFrequencyMhz MHz"
        requestedChannel > 0 -> "channel $requestedChannel (requested, ${WifiP2pOperatingChannelPolicy.frequencyMhzFor(requestedChannel)} MHz)"
        else -> "unknown"
    }
}

/**
 * Reads the 2.4 GHz neighbourhood once before a pre-Android-10 group is brought up, and names the
 * emptiest of channels 1, 6 and 11 ([WifiP2pOperatingChannelPolicy.leastCrowded24GhzChannel]).
 *
 * Main-thread object (the callbacks and the timeout run on [handler]); never blocks. Uses the
 * scan the platform already holds when it is younger than [FRESH_MS], otherwise asks for exactly
 * one more and waits at most [WAIT_MS] for it. Every failure (no permission, no Wi-Fi service,
 * a refused scan, an exception) answers channel 6, the fixed choice that shipped before this.
 * Must only be asked while no group and no session exist: the caller guards that.
 */
class WifiP2pChannelSurvey(private val context: Context, private val handler: Handler) {

    private val waiting = ArrayList<(Int) -> Unit>()
    private var receiver: BroadcastReceiver? = null
    private var timeout: Runnable? = null

    /** Calls [onChosen] exactly once, on the handler's thread. */
    fun choose(onChosen: (Int) -> Unit) {
        if (receiver != null) { waiting.add(onChosen); return }   // a scan is already in flight
        val wifi = try { context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager } catch (_: Exception) { null }
        if (wifi == null || !hasLocationPermission()) {
            AppLog.i("WifiDirectManager: channel survey skipped (${if (wifi == null) "no WiFi service" else "no location permission"}), using channel ${WifiP2pOperatingChannelPolicy.CHANNEL_24_GHZ}.")
            onChosen(WifiP2pOperatingChannelPolicy.CHANNEL_24_GHZ)
            return
        }
        val held = readResults(wifi)
        val ageMs = newestAgeMs(held)
        if (held != null && held.isNotEmpty() && ageMs != null && ageMs < FRESH_MS) {
            AppLog.i("WifiDirectManager: channel survey uses the scan the platform holds (${ageMs}ms old, ${held.size} networks).")
            onChosen(decide(held))
            return
        }
        waiting.add(onChosen)
        val started = try {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) { finish(wifi, "scan finished") }
            }
            context.applicationContext.registerReceiver(r, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), null, handler)
            receiver = r
            @Suppress("DEPRECATION")
            wifi.startScan()
        } catch (e: Exception) {
            AppLog.w("WifiDirectManager: channel survey could not start a scan: ${e.message}")
            false
        }
        if (!started) { finish(wifi, "scan not started"); return }
        val t = Runnable { finish(wifi, "scan timed out after ${WAIT_MS}ms") }
        timeout = t
        handler.postDelayed(t, WAIT_MS)
    }

    private fun finish(wifi: WifiManager, why: String) {
        val r = receiver
        if (r != null) { try { context.applicationContext.unregisterReceiver(r) } catch (_: Exception) {} }
        receiver = null
        timeout?.let { handler.removeCallbacks(it) }
        timeout = null
        val results = readResults(wifi)
        AppLog.i("WifiDirectManager: channel survey: $why, ${results?.size ?: 0} networks read.")
        val channel = decide(results ?: emptyList())
        val callbacks = ArrayList(waiting)
        waiting.clear()
        for (cb in callbacks) cb(channel)
    }

    private fun decide(results: List<ScanResult>): Int {
        val observations = results.map { WifiP2pOperatingChannelPolicy.ApObservation(it.frequency, it.level) }
        val scores = WifiP2pOperatingChannelPolicy.crowding24Ghz(observations)
        val channel = WifiP2pOperatingChannelPolicy.leastCrowded24GhzChannel(observations)
        val on24 = observations.count { WifiP2pOperatingChannelPolicy.channel24For(it.frequencyMhz) != 0 }
        AppLog.i("WifiDirectManager: 2.4 GHz crowding ($on24 of ${observations.size} networks on 2.4 GHz): " +
            scores.entries.joinToString { "ch${it.key}=${it.value}" } + " -> choosing channel $channel.")
        return channel
    }

    @SuppressLint("MissingPermission")
    private fun readResults(wifi: WifiManager): List<ScanResult>? = try { wifi.scanResults } catch (e: Exception) {
        AppLog.w("WifiDirectManager: channel survey could not read scan results: ${e.message}")
        null
    }

    /** Age of the newest result, from its boot-clock timestamp (microseconds); null when unreadable. */
    private fun newestAgeMs(results: List<ScanResult>?): Long? {
        val newest = results?.maxOfOrNull { it.timestamp } ?: return null
        if (newest <= 0L) return null
        return (SystemClock.elapsedRealtime() - newest / 1000).coerceAtLeast(0)
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val FRESH_MS = 60_000L
        const val WAIT_MS = 4_000L
    }
}
