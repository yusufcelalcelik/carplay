package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

import org.junit.Assert.*
import org.junit.Test

class HandshakeTimelineTest {
    @Test fun `tcp connect line reports both intervals once`() {
        val t = HandshakeTimeline(1_000)
        t.startResponse(3_000)
        val line = t.tcpConnected(9_500)!!
        assertTrue(line.contains("+8500 ms after the AA channel opened"))
        assertTrue(line.contains("6500 ms after WifiStartResponse"))
        assertNull(t.tcpConnected(9_600))
    }

    @Test fun `overdue hint appears once after the window and only after a start response`() {
        val t = HandshakeTimeline(0, joinTimeoutMs = 10_000)
        assertNull(t.joinOverdue(60_000))
        t.startResponse(1_000)
        assertNull(t.joinOverdue(10_999))
        val hint = t.joinOverdue(11_000)!!
        assertTrue(hint.contains("SSID") && hint.contains("BSSID") && hint.contains("2.4 GHz"))
        assertNull(t.joinOverdue(20_000))
    }

    @Test fun `no hint once the phone has connected`() {
        val t = HandshakeTimeline(0, joinTimeoutMs = 10_000)
        t.startResponse(1_000); t.tcpConnected(5_000)
        assertNull(t.joinOverdue(30_000))
    }
}
