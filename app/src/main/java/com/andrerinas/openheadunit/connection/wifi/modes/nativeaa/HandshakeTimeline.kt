package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

/**
 * Timing of one wireless handshake, from the phone opening the Android Auto channel to its TCP connect, and
 * the check that the phone really came to the TCP server after it acknowledged WifiStartResponse. Pure: the
 * caller passes monotonic milliseconds and logs what comes back.
 */
class HandshakeTimeline(
    /** When the phone opened the AA channel (monotonic ms). */
    private val channelOpenedAt: Long,
    private val joinTimeoutMs: Long = JOIN_TIMEOUT_MS,
) {
    companion object {
        /** Association, WPS and DHCP have been measured at up to 21 s, so the phone gets this long before the hint. */
        const val JOIN_TIMEOUT_MS = 25_000L
    }

    private var startResponseAt = -1L
    private var connectedAt = -1L
    private var timeoutReported = false

    /** One timing line for [what], e.g. "WifiVersionResponse". */
    fun mark(what: String, now: Long): String = "NativeAA: [TIMING] $what +${now - channelOpenedAt} ms after the phone opened the AA channel"

    /** The phone acknowledged WifiStartResponse successfully: from here it should dial the TCP server. */
    fun startResponse(now: Long): String {
        if (startResponseAt < 0) startResponseAt = now
        return mark("WifiStartResponse (phone accepted the endpoint, now waiting for its TCP connect to port 5288 within ${joinTimeoutMs / 1000}s)", now)
    }

    /** The phone's TCP session arrived. Returns the line to log, once. */
    fun tcpConnected(now: Long): String? {
        if (connectedAt >= 0) return null
        connectedAt = now
        val sinceAck = if (startResponseAt >= 0) ", ${now - startResponseAt} ms after WifiStartResponse" else ""
        return "NativeAA: [TIMING] phone connected to TCP +${now - channelOpenedAt} ms after the AA channel opened$sinceAck"
    }

    /** Non-null exactly once: the phone acknowledged the start but never connected within the window. */
    fun joinOverdue(now: Long): String? {
        if (startResponseAt < 0 || connectedAt >= 0 || timeoutReported || now - startResponseAt < joinTimeoutMs) return null
        timeoutReported = true
        return "NativeAA: the phone acknowledged WifiStartResponse ${(now - startResponseAt) / 1000}s ago but has not connected to TCP port 5288. " +
            "Most likely it did not join the Wi-Fi Direct group: check that the SSID, BSSID and WPA2 key sent in WifiInfoResponse match the group " +
            "this unit really created (the BSSID must be the P2P interface's own address), that the group is on 2.4 GHz " +
            "(the phone may not support the group's channel), and that the phone's Wi-Fi is on and not held by another network."
    }
}
