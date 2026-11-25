package com.andrerinas.openheadunit.fiorino

import android.location.Location
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Only live sensor callbacks feed this (CAN-bus broadcast, GPS speed, speed derived from GPS fixes).
 * Resent navigation fixes cannot refresh speed freshness. A reading older than 5 s is not current.
 */
internal object VehicleSpeed {
    private val lock = Any()
    private val samples = HashMap<SpeedSource, SpeedSample>()
    private val derived = DerivedSpeed()
    private val smoother = SpeedSmoother()
    private val logged = HashSet<SpeedSource>()
    private val rejectLimiter = ReasonLimiter(30_000L)
    private var firstFixLogged = false
    private var delivered = false
    private var sessionStartMs = 0L

    /** A new speed-volume session: forget everything and start the "no source" clock. */
    fun beginSession() = synchronized(lock) {
        resetLocked()
        sessionStartMs = SystemClock.elapsedRealtime()
    }

    fun clear() = synchronized(lock) { resetLocked(); sessionStartMs = 0L }

    private fun resetLocked() {
        samples.clear(); logged.clear(); derived.reset(); smoother.reset(); delivered = false
        firstFixLogged = false; rejectLimiter.reset()
    }

    fun update(location: Location) {
        val nowMs = SystemClock.elapsedRealtime()
        val rejection = FixPolicy.rejection(location.isFromMockProvider, location.hasAccuracy(), location.accuracy)
        synchronized(lock) {
            if (!firstFixLogged) {
                firstFixLogged = true
                val nanosSkew = FixPolicy.skewMs(location.elapsedRealtimeNanos / 1_000_000, nowMs)
                val wallSkew = FixPolicy.skewMs(location.time, System.currentTimeMillis())
                AppLog.i("VehicleSpeed: first fix provider=${location.provider} hasSpeed=${location.hasSpeed()} " +
                    "speed=${if (location.hasSpeed()) location.speed else "n/a"} m/s accuracy=" +
                    "${if (location.hasAccuracy()) location.accuracy else "n/a"} m, elapsedRealtimeNanos skew=${nanosSkew ?: "unset"} ms, " +
                    "time skew=${wallSkew ?: "unset"} ms (fix clocks are ignored; stamped on receipt)" +
                    (rejection?.let { ", REJECTED: ${it.label}" } ?: ""))
            }
            if (rejection != null) {
                val n = rejectLimiter.allow(rejection.name, nowMs)
                if (n > 0) AppLog.w("VehicleSpeed: fix rejected (${rejection.label}), $n since last report")
                return
            }
            if (location.hasSpeed()) {
                derived.reset()
                val kmh = location.speed * 3.6f
                if (kmh.isFinite() && kmh in 0f..250f) store(SpeedSample(kmh, nowMs, SpeedSource.GPS))
                else {
                    val n = rejectLimiter.allow("BAD_SPEED", nowMs)
                    if (n > 0) AppLog.w("VehicleSpeed: fix speed out of range (${location.speed} m/s), $n since last report")
                }
            } else {
                val acc = if (location.hasAccuracy()) location.accuracy else null
                val kmh = derived.onFix(location.latitude, location.longitude, nowMs, acc)
                if (kmh != null) store(SpeedSample(kmh, nowMs, SpeedSource.GPS_DERIVED))
                else {
                    val n = rejectLimiter.allow("NO_SPEED", nowMs)
                    if (n > 0) AppLog.w("VehicleSpeed: fix without speed and no derivable speed yet, $n since last report")
                }
            }
        }
    }

    /** Passive CAN-bus decoder broadcast (km/h). */
    fun updateFromCan(kmh: Float) {
        if (!kmh.isFinite() || kmh !in 0f..CanSpeedParser.MAX_KMH) return
        synchronized(lock) { store(SpeedSample(kmh, SystemClock.elapsedRealtime(), SpeedSource.CANBUS)) }
    }

    /** Speed over ground from a valid raw RMC sentence (km/h). */
    fun updateFromNmea(kmh: Float) {
        if (!kmh.isFinite() || kmh !in 0f..CanSpeedParser.MAX_KMH) return
        synchronized(lock) { store(SpeedSample(kmh, SystemClock.elapsedRealtime(), SpeedSource.NMEA)) }
    }

    private fun store(sample: SpeedSample) {
        samples[sample.source] = sample
        delivered = true
        if (logged.add(sample.source)) AppLog.i("VehicleSpeed: first reading from source=${sample.source.label}")
        syncSmoother(sample.atMs)
    }

    /** Feeds the smoother the reading the selection currently picks, once per distinct reading. */
    private fun syncSmoother(nowMs: Long) {
        val p = SpeedSelection.pick(samples.values, nowMs) ?: return
        if (p.source == smoother.lastReadingSource && p.atMs == smoother.lastReadingAtMs) return
        smoother.accept(p.kmh, p.atMs, p.source)
    }

    private fun pickNow(): SpeedSample? = synchronized(lock) {
        SpeedSelection.pick(samples.values, SystemClock.elapsedRealtime())
    }

    /** The steady speed (median of three, smoothed, dropouts under 5 s held), or null. */
    fun current(): Float? = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        syncSmoother(now)
        smoother.value(now)
    }
    fun currentSource(): SpeedSource? = pickNow()?.source

    /** Raw (unsmoothed) and smoothed speed with the source, for logs and /status. */
    fun snapshot(): SpeedSnapshot = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        syncSmoother(now)
        val p = SpeedSelection.pick(samples.values, now)
        SpeedSnapshot(p?.kmh, smoother.value(now), p?.source, p?.let { now - it.atMs })
    }

    fun availability(): SpeedAvailability = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        SpeedAvailabilityPolicy.of(SpeedSelection.pick(samples.values, now) != null, delivered,
            sessionStartMs.takeIf { it > 0 }?.let { now - it })
    }
}
