package com.andrerinas.openheadunit.fiorino

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Where a vehicle speed came from. Lower [priority] wins when several are fresh. */
internal enum class SpeedSource(val label: String, val priority: Int) {
    /** Broadcast by the head unit's CAN-bus decoder (com.microntek.canbus.speed): wheel speed. */
    CANBUS("canbus", 0),
    /** Doppler speed reported by the GPS chip itself. */
    GPS("gps", 1),
    /** Speed-over-ground from a raw $xxRMC NMEA sentence, for chips whose Location lacks a speed. */
    NMEA("nmea", 2),
    /** Speed derived from the distance between two consecutive real GPS fixes. */
    GPS_DERIVED("gps-derived", 3)
}

internal data class SpeedSample(val kmh: Float, val atMs: Long, val source: SpeedSource)

internal object SpeedSelection {
    const val FRESH_MS = 5000L
    /** A CAN decoder that is not wired to a speed signal reports 0 forever; GPS beats it above this. */
    const val CAN_ZERO_OVERRIDE_KMH = 5f

    fun isFresh(sample: SpeedSample, nowMs: Long) = nowMs - sample.atMs in 0..FRESH_MS

    fun pick(samples: Collection<SpeedSample?>, nowMs: Long): SpeedSample? {
        val fresh = samples.filterNotNull().filter { isFresh(it, nowMs) }
        val can = fresh.firstOrNull { it.source == SpeedSource.CANBUS }
        val others = fresh.filter { it.source != SpeedSource.CANBUS }
            .sortedWith(compareBy({ it.source.priority }, { nowMs - it.atMs }))
        val gps = others.firstOrNull()
        if (can == null) return gps
        if (can.kmh <= 0f && gps != null && gps.kmh > CAN_ZERO_OVERRIDE_KMH) return gps
        return can
    }
}

/** Parses the "speed" extra of com.microntek.canbus.speed (a decimal string such as "57"). */
internal object CanSpeedParser {
    const val MAX_KMH = 250f
    fun parse(raw: String?): Float? {
        val value = raw?.trim()?.toFloatOrNull() ?: return null
        return value.takeIf { it.isFinite() && it in 0f..MAX_KMH }
    }
}

/**
 * Speed from consecutive real fixes, for chips that deliver positions without a speed.
 * Anything that looks like a jump, a gap or a poor fix breaks the chain instead of producing a number.
 */
internal class DerivedSpeed {
    private var anchorLat = 0.0
    private var anchorLon = 0.0
    private var anchorMs = 0L
    private var anchored = false
    private var lastMs: Float? = null

    fun reset() { anchored = false; lastMs = null }

    /** @return km/h, or null when this fix cannot yield a trustworthy speed. */
    fun onFix(lat: Double, lon: Double, atMs: Long, accuracyM: Float?): Float? {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (accuracyM != null && accuracyM > MAX_ACCURACY_M) return null
        if (!anchored) { anchor(lat, lon, atMs); return null }
        val dt = atMs - anchorMs
        if (dt < 0 || dt > MAX_GAP_MS) { anchor(lat, lon, atMs); return null }
        if (dt < MIN_INTERVAL_MS) return null // too close together to measure; keep the older anchor
        val v = distanceM(anchorLat, anchorLon, lat, lon) / (dt / 1000.0)
        val previous = lastMs
        if (v > MAX_MS || (previous != null && abs(v - previous) > MAX_STEP_MS)) {
            anchor(lat, lon, atMs); return null
        }
        anchor(lat, lon, atMs)
        val speed = if (v < STILL_MS) 0.0 else v
        lastMs = speed.toFloat()
        return (speed * 3.6).toFloat()
    }

    private fun anchor(lat: Double, lon: Double, atMs: Long) {
        anchorLat = lat; anchorLon = lon; anchorMs = atMs; anchored = true; lastMs = null
    }

    companion object {
        const val MAX_ACCURACY_M = 50f
        const val MAX_GAP_MS = 5000L
        const val MIN_INTERVAL_MS = 500L
        const val MAX_MS = 250.0 / 3.6
        const val MAX_STEP_MS = 15f
        /** Below this, jitter of a parked receiver is indistinguishable from motion. */
        const val STILL_MS = 1.0

        fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
            val dp = p2 - p1; val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * r * atan2(sqrt(a), sqrt(1 - a))
        }
    }
}

internal enum class SpeedAvailability { ACTIVE, WAITING, NONE }

internal object SpeedAvailabilityPolicy {
    /** A cold GPS can take a minute or two to lock; beyond this with nothing at all, say so. */
    const val NONE_AFTER_MS = 60_000L

    /** @param sessionAgeMs how long the speed-volume session has run, or null if none is running. */
    fun of(hasCurrent: Boolean, everDelivered: Boolean, sessionAgeMs: Long?): SpeedAvailability = when {
        hasCurrent -> SpeedAvailability.ACTIVE
        !everDelivered && sessionAgeMs != null && sessionAgeMs >= NONE_AFTER_MS -> SpeedAvailability.NONE
        else -> SpeedAvailability.WAITING
    }
}

/** Speed over ground from a $GPRMC / $GNRMC / $GLRMC sentence. */
internal object NmeaRmc {
    private const val KNOT_KMH = 1.852f

    /** The comma separated fields of a checksum-valid RMC sentence (without `$` and checksum), or null. */
    private fun fields(sentence: String?): List<String>? {
        val line = sentence?.trim() ?: return null
        if (line.length < 7 || line[0] != '$' || !line.substring(3, 6).equals("RMC")) return null
        val star = line.indexOf('*')
        val body = if (star > 0) line.substring(1, star) else line.substring(1)
        if (star > 0) {
            val expected = line.substring(star + 1).take(2).toIntOrNull(16) ?: return null
            if (body.fold(0) { acc, c -> acc xor c.code } != expected) return null
        }
        return body.split(',')
    }

    /** @return km/h, or null for any other sentence, a void fix, an empty speed or a bad checksum. */
    fun parseSpeedKmh(sentence: String?): Float? {
        val f = fields(sentence) ?: return null
        if (f.size < 8 || f[2] != "A") return null
        val knots = f[7].toFloatOrNull() ?: return null
        val kmh = knots * KNOT_KMH
        return kmh.takeIf { it.isFinite() && it in 0f..CanSpeedParser.MAX_KMH }
    }

    /**
     * The UTC instant (epoch milliseconds) the satellites report in a valid RMC sentence: time of day
     * `hhmmss(.sss)` and date `ddmmyy`. Null for any other sentence, a void fix or an impossible date.
     */
    fun parseUtcMillis(sentence: String?): Long? {
        val f = fields(sentence) ?: return null
        if (f.size < 10 || f[2] != "A") return null
        val time = f[1]
        val date = f[9]
        if (time.length < 6 || date.length != 6 || !time.take(6).all { it.isDigit() } || !date.all { it.isDigit() }) return null
        val hour = time.substring(0, 2).toInt()
        val minute = time.substring(2, 4).toInt()
        val second = time.substring(4, 6).toInt()
        val fraction = if (time.length > 7 && time[6] == '.') time.substring(7).takeIf { it.all(Char::isDigit) } else ""
        val millis = ((fraction ?: return null) + "000").take(3).toInt()
        val day = date.substring(0, 2).toInt()
        val month = date.substring(2, 4).toInt()
        val year = 2000 + date.substring(4, 6).toInt()
        if (hour > 23 || minute > 59 || second > 60 || day !in 1..31 || month !in 1..12) return null
        val cal = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"))
        cal.isLenient = false
        cal.clear()
        return try {
            cal.set(year, month - 1, day, hour, minute, second.coerceAtMost(59))
            cal.set(java.util.Calendar.MILLISECOND, millis)
            cal.timeInMillis
        } catch (_: IllegalArgumentException) { null }
    }
}

internal enum class GpsCondition { INACTIVE, NO_PERMISSION, OFF, NO_SIGNAL, FIX }

/** What the receiver is doing, as far as the app can tell from callbacks. Updated by GpsLocation. */
internal object GpsHealth {
    @Volatile var active = false
    @Volatile var permission = true
    @Volatile var providerEnabled = true
    @Volatile var satellitesInView = 0
    @Volatile var satellitesUsed = 0
    @Volatile var lastFixElapsedMs = 0L
    @Volatile var nmeaSentences = 0

    fun reset() {
        active = false; permission = true; providerEnabled = true
        satellitesInView = 0; satellitesUsed = 0; lastFixElapsedMs = 0L; nmeaSentences = 0
    }

    fun condition(nowMs: Long): GpsCondition = GpsConditionPolicy.of(
        active, permission, providerEnabled, lastFixElapsedMs.takeIf { it > 0 }?.let { nowMs - it })
}

internal object GpsConditionPolicy {
    const val FIX_FRESH_MS = 5000L
    fun of(active: Boolean, permission: Boolean, providerEnabled: Boolean, fixAgeMs: Long?): GpsCondition = when {
        !active -> GpsCondition.INACTIVE
        !permission -> GpsCondition.NO_PERMISSION
        !providerEnabled -> GpsCondition.OFF
        fixAgeMs != null && fixAgeMs in 0..FIX_FRESH_MS -> GpsCondition.FIX
        else -> GpsCondition.NO_SIGNAL
    }
}

internal enum class SpeedStatusKind { ACTIVE, WAITING, NO_PERMISSION, GPS_OFF, NO_SIGNAL, FIX_NO_SPEED, NO_SOURCE }

internal object SpeedStatusPolicy {
    /** Picks the single line shown in settings; the real receiver state beats a generic "none". */
    fun of(availability: SpeedAvailability, gps: GpsCondition): SpeedStatusKind = when {
        availability == SpeedAvailability.ACTIVE -> SpeedStatusKind.ACTIVE
        gps == GpsCondition.NO_PERMISSION -> SpeedStatusKind.NO_PERMISSION
        gps == GpsCondition.OFF -> SpeedStatusKind.GPS_OFF
        gps == GpsCondition.NO_SIGNAL -> SpeedStatusKind.NO_SIGNAL
        gps == GpsCondition.FIX -> SpeedStatusKind.FIX_NO_SPEED
        availability == SpeedAvailability.NONE -> SpeedStatusKind.NO_SOURCE
        else -> SpeedStatusKind.WAITING
    }
}

internal enum class FixRejection(val label: String) { MOCK("mock provider"), POOR_ACCURACY("accuracy above 50 m") }

internal object FixPolicy {
    const val MAX_ACCURACY_M = 50f
    fun rejection(mock: Boolean, hasAccuracy: Boolean, accuracyM: Float): FixRejection? = when {
        mock -> FixRejection.MOCK
        hasAccuracy && accuracyM > MAX_ACCURACY_M -> FixRejection.POOR_ACCURACY
        else -> null
    }

    /**
     * A fix handed to a live location callback is current by definition, so it is stamped with the
     * receipt time. The fix's own clocks are only reported: a head unit's RTC is often years off,
     * and some HALs leave elapsedRealtimeNanos at 0 or on another clock, so using them to judge
     * freshness rejected every fix.
     */
    fun skewMs(fixClockMs: Long, nowMs: Long): Long? = if (fixClockMs > 0) nowMs - fixClockMs else null
}

/** Lets a repeating condition be logged now and then instead of on every callback. */
internal class ReasonLimiter(private val intervalMs: Long) {
    private val last = HashMap<String, Long>()
    private val count = HashMap<String, Int>()

    /** @return how many events (including this one) the line stands for, or 0 to stay silent. */
    fun allow(key: String, nowMs: Long): Int {
        val n = (count[key] ?: 0) + 1
        val previous = last[key]
        if (previous == null || nowMs - previous >= intervalMs) {
            last[key] = nowMs; count[key] = 0
            return n
        }
        count[key] = n
        return 0
    }
    fun reset() { last.clear(); count.clear() }
}
