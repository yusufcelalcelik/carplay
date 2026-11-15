package com.andrerinas.openheadunit.aap

/**
 * Pure decisions about how long a wired (USB AOA) session may be silent or blocked before it is
 * treated as a dead link.
 *
 * On USB the reader tolerates a quiet bus forever (a bulk-read timeout is "carry on"), and a bulk
 * write that merely stalls for a moment used to end the session after 250 ms. Both were reported
 * as "the session drops / the sound dies and only a replug helps". These constants and functions
 * hold the numbers so they can be tested without a clock or a device.
 *
 * The phone pings on CONTROL about once a second for the life of a session, so ten seconds of
 * complete inbound silence is not a quiet screen, it is a dead link.
 */
object LinkLivenessPolicy {

    /** Bulk OUT timeout for the USB transport. A partial write is still fatal (see AapTlsWriter). */
    const val USB_WRITE_TIMEOUT_MS = 2_500

    /** The socket path's timeout, unchanged. */
    const val SOCKET_WRITE_TIMEOUT_MS = 250

    /** No inbound message at all for this long, once established, ends a USB session. */
    const val SILENCE_LIMIT_MS = 10_000L

    /** A gap longer than this is worth a log line (rate limited by [GAP_LOG_INTERVAL_MS]). */
    const val GAP_LOG_THRESHOLD_MS = 3_000L

    const val GAP_LOG_INTERVAL_MS = 1_000L

    /** How often the watchdog looks. */
    const val TICK_MS = 1_000L

    /** Read-error patience once an established direct USB session is running. */
    const val DIRECT_READ_ERROR_PATIENCE_MS = 15_000L

    /** Patience for a dongle relaying over Wi-Fi, which can recover on its own. */
    const val DONGLE_READ_ERROR_PATIENCE_MS = 60_000L

    fun writeTimeoutMs(isUsb: Boolean): Int = if (isUsb) USB_WRITE_TIMEOUT_MS else SOCKET_WRITE_TIMEOUT_MS

    /**
     * Patience for consecutive failed bulk reads. [watchdogApplies] is true for a session on which
     * the silence watchdog runs; the code cannot tell a direct phone from a dongle (both enumerate
     * as an accessory 0x18D1:0x2D0x), so in practice that is every established USB AOA session.
     */
    fun readErrorPatienceMs(watchdogApplies: Boolean): Long =
        if (watchdogApplies) DIRECT_READ_ERROR_PATIENCE_MS else DONGLE_READ_ERROR_PATIENCE_MS

    /** The later of the last inbound message and the moment the session became established. */
    fun lastActivityMs(lastInboundMs: Long, establishedAtMs: Long): Long = maxOf(lastInboundMs, establishedAtMs)

    /** Silence so far, or 0 before the session is established ([establishedAtMs] == 0). */
    fun silenceMs(nowMs: Long, lastInboundMs: Long, establishedAtMs: Long): Long {
        if (establishedAtMs == 0L) return 0L
        return (nowMs - lastActivityMs(lastInboundMs, establishedAtMs)).coerceAtLeast(0L)
    }

    fun isSilent(nowMs: Long, lastInboundMs: Long, establishedAtMs: Long): Boolean =
        silenceMs(nowMs, lastInboundMs, establishedAtMs) > SILENCE_LIMIT_MS

    /** Whether to print the gap line now: a long enough gap, and not printed within the last second. */
    fun shouldLogGap(nowMs: Long, lastInboundMs: Long, establishedAtMs: Long, lastLoggedMs: Long): Boolean =
        silenceMs(nowMs, lastInboundMs, establishedAtMs) > GAP_LOG_THRESHOLD_MS &&
            (lastLoggedMs == 0L || nowMs - lastLoggedMs >= GAP_LOG_INTERVAL_MS)
}
