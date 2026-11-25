package com.andrerinas.openheadunit.fiorino

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog
import kotlin.math.abs

/** What the head unit's own clock is doing compared with the satellites. Pure. */
internal object ClockSkewPolicy {
    /** The skew worth showing and acting on. */
    const val THRESHOLD_MS = 60_000L

    /** Larger than this is a broken GPS date (week rollover), not a drifting clock: never acted upon. */
    const val IMPLAUSIBLE_MS = 36 * 3_600_000L

    enum class Decision { NONE, ALREADY_TRIED, IMPLAUSIBLE, UNIT_SYNC_OFF, TRIGGER_UNIT_SYNC }

    /** @param unitGpsSyncSetting the unit's own `Settings.System` "gpsupdatetime" (1 = sync the clock from GPS), if readable. */
    fun decide(skewMs: Long, alreadyTried: Boolean, unitGpsSyncSetting: Int?): Decision = when {
        abs(skewMs) <= THRESHOLD_MS -> Decision.NONE
        alreadyTried -> Decision.ALREADY_TRIED
        abs(skewMs) > IMPLAUSIBLE_MS -> Decision.IMPLAUSIBLE
        unitGpsSyncSetting != 1 -> Decision.UNIT_SYNC_OFF
        else -> Decision.TRIGGER_UNIT_SYNC
    }

    /** "58 dk", "1 sa 5 dk", "2 sa", "3 gün 4 sa". */
    fun durationText(skewMs: Long): String {
        val minutes = (abs(skewMs) + 30_000L) / 60_000L
        val days = minutes / 1440
        val hours = minutes % 1440 / 60
        val mins = minutes % 60
        return when {
            days > 0 -> "$days gün" + if (hours > 0) " $hours sa" else ""
            hours > 0 -> "$hours sa" + if (mins > 0) " $mins dk" else ""
            else -> "$mins dk"
        }
    }

    /** "Teyp saati 58 dk geri (GPS)" when the unit's clock is behind GPS time, "... ileri ..." when ahead; null when close. */
    fun statusText(skewMs: Long?): String? {
        if (skewMs == null || abs(skewMs) <= THRESHOLD_MS) return null
        return "Teyp saati ${durationText(skewMs)} ${if (skewMs > 0) "geri" else "ileri"} (GPS)"
    }
}

/**
 * GPS UTC minus the system clock, measured from valid RMC sentences (the fix's own `Location.time` only
 * when no NMEA arrives, since some HALs fill it from the system clock). Nothing else depends on it.
 */
internal object ClockSkew {
    data class Snapshot(val skewMs: Long, val ageMs: Long, val source: String)

    /** Reported by the unit's own GPS-time service when the clock is off; see [trigger]. */
    const val ACTION_GPS_AUTO_UPDATE = "com.microntek.gpsautoupdate"
    private const val SETTING_UNIT_GPS_SYNC = "gpsupdatetime"
    /** How long the unit's service gets to apply 8 fixes before the result is looked at. */
    private const val LOOKUP_MS = 5000L

    private val lock = Any()
    private var skewMs: Long? = null
    private var atElapsedMs = 0L
    private var source = ""
    private var tried = false
    private var triggeredAtElapsed = 0L
    private var corrected = false

    /** A new GPS subscription: log and try again once. */
    fun beginSession() = synchronized(lock) { skewMs = null; tried = false; corrected = false; triggeredAtElapsed = 0L }

    fun snapshot(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Snapshot? = synchronized(lock) {
        skewMs?.let { Snapshot(it, nowElapsedMs - atElapsedMs, source) }
    }

    /** Text for the settings page, only while the skew is large and measured within the last two minutes. */
    fun statusText(nowElapsedMs: Long = SystemClock.elapsedRealtime()): String? =
        snapshot(nowElapsedMs)?.takeIf { it.ageMs <= 120_000L }?.let { ClockSkewPolicy.statusText(it.skewMs) }

    fun onNmea(context: Context, gpsUtcMs: Long) = record(context, gpsUtcMs, "nmea")

    fun onFixTime(context: Context, fixTimeMs: Long) {
        // Location.time is only trusted when no RMC sentence ever gave a time.
        if (GpsHealth.nmeaSentences == 0 && fixTimeMs > 0) record(context, fixTimeMs, "fix")
    }

    private fun record(context: Context, gpsUtcMs: Long, src: String) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val skew = gpsUtcMs - System.currentTimeMillis()
        val decision: ClockSkewPolicy.Decision
        var unitSetting: Int? = null
        synchronized(lock) {
            skewMs = skew; atElapsedMs = nowElapsed; source = src
            if (tried && !corrected && triggeredAtElapsed > 0 && nowElapsed - triggeredAtElapsed > LOOKUP_MS &&
                abs(skew) <= ClockSkewPolicy.THRESHOLD_MS) {
                corrected = true
                AppLog.i("ClockSkew: unit clock is now within ${ClockSkewPolicy.THRESHOLD_MS / 1000} s of GPS time (skew $skew ms)")
            }
            if (abs(skew) > ClockSkewPolicy.THRESHOLD_MS && !tried) {
                unitSetting = readUnitSetting(context)
            }
            decision = ClockSkewPolicy.decide(skew, tried, unitSetting)
            if (decision != ClockSkewPolicy.Decision.NONE && decision != ClockSkewPolicy.Decision.ALREADY_TRIED) tried = true
            if (decision == ClockSkewPolicy.Decision.TRIGGER_UNIT_SYNC) triggeredAtElapsed = nowElapsed
        }
        when (decision) {
            ClockSkewPolicy.Decision.NONE, ClockSkewPolicy.Decision.ALREADY_TRIED -> {}
            ClockSkewPolicy.Decision.IMPLAUSIBLE ->
                AppLog.w("ClockSkew: GPS time ($src) differs from the unit clock by ${ClockSkewPolicy.durationText(skew)}; implausible, ignored")
            ClockSkewPolicy.Decision.UNIT_SYNC_OFF ->
                AppLog.w("ClockSkew: ${ClockSkewPolicy.statusText(skew)} (skew $skew ms, source $src). " +
                    "The unit's own GPS time sync is not enabled (Settings.System $SETTING_UNIT_GPS_SYNC=${unitSetting ?: "unset"}); clock left alone")
            ClockSkewPolicy.Decision.TRIGGER_UNIT_SYNC -> {
                AppLog.w("ClockSkew: ${ClockSkewPolicy.statusText(skew)} (skew $skew ms, source $src). " +
                    "Restarting the unit's own GPS time sync ($ACTION_GPS_AUTO_UPDATE en=false, then en=true)")
                trigger(context)
            }
        }
    }

    private fun readUnitSetting(context: Context): Int? = try {
        val cr = context.contentResolver
        val raw = android.provider.Settings.System.getString(cr, SETTING_UNIT_GPS_SYNC)
        raw?.toIntOrNull()
    } catch (_: Exception) { null }

    /**
     * MicrontekTimeUpdateServer (com.microntek.timeupdateserver) listens for this broadcast without a
     * permission: en=false drops its GPS listeners, en=true starts them again, after which the service
     * sets the system clock from the 8th fix's time (only while the unit's "gpsupdatetime" setting is 1,
     * which [decide] checked). The app never sets the clock itself.
     */
    private fun trigger(context: Context) {
        try {
            context.sendBroadcast(Intent(ACTION_GPS_AUTO_UPDATE).putExtra("en", false))
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try { context.sendBroadcast(Intent(ACTION_GPS_AUTO_UPDATE).putExtra("en", true)) }
                catch (e: Exception) { AppLog.w("ClockSkew: could not restart the unit's GPS time sync: ${e.message}") }
            }, 1000L)
        } catch (e: Exception) {
            AppLog.w("ClockSkew: could not reach the unit's GPS time sync: ${e.message}")
        }
    }
}
