package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkLivenessPolicyTest {

    private val established = 100_000L

    @Test fun `usb writes get 2500 ms and the socket keeps 250 ms`() {
        assertEquals(2_500, LinkLivenessPolicy.writeTimeoutMs(isUsb = true))
        assertEquals(250, LinkLivenessPolicy.writeTimeoutMs(isUsb = false))
    }

    @Test fun `nothing is silent before the session is established`() {
        assertEquals(0L, LinkLivenessPolicy.silenceMs(500_000L, 0L, 0L))
        assertFalse(LinkLivenessPolicy.isSilent(500_000L, 0L, 0L))
    }

    @Test fun `silence is measured from establishment until the first message`() {
        assertFalse(LinkLivenessPolicy.isSilent(established + 10_000L, 0L, established))
        assertTrue(LinkLivenessPolicy.isSilent(established + 10_001L, 0L, established))
    }

    @Test fun `silence is measured from the last inbound message once there is one`() {
        val last = established + 40_000L
        assertFalse(LinkLivenessPolicy.isSilent(last + 10_000L, last, established))
        assertTrue(LinkLivenessPolicy.isSilent(last + 10_001L, last, established))
        assertEquals(2_500L, LinkLivenessPolicy.silenceMs(last + 2_500L, last, established))
    }

    @Test fun `a message from a previous session cannot make a new one look silent`() {
        // lastInbound older than establishment: establishment wins.
        assertEquals(1_000L, LinkLivenessPolicy.silenceMs(established + 1_000L, established - 90_000L, established))
    }

    @Test fun `a clock reading before the last message is not negative silence`() {
        assertEquals(0L, LinkLivenessPolicy.silenceMs(established, established + 5L, established))
    }

    @Test fun `the gap line needs more than three seconds and at most one per second`() {
        val last = established + 1_000L
        assertFalse(LinkLivenessPolicy.shouldLogGap(last + 3_000L, last, established, 0L))
        assertTrue(LinkLivenessPolicy.shouldLogGap(last + 3_001L, last, established, 0L))
        assertFalse(LinkLivenessPolicy.shouldLogGap(last + 3_500L, last, established, last + 3_001L))
        assertTrue(LinkLivenessPolicy.shouldLogGap(last + 4_001L, last, established, last + 3_001L))
    }

    @Test fun `no gap line before establishment`() {
        assertFalse(LinkLivenessPolicy.shouldLogGap(900_000L, 0L, 0L, 0L))
    }

    @Test fun `read error patience is 15 s with the watchdog and 60 s without`() {
        assertEquals(15_000L, LinkLivenessPolicy.readErrorPatienceMs(watchdogApplies = true))
        assertEquals(60_000L, LinkLivenessPolicy.readErrorPatienceMs(watchdogApplies = false))
    }

    @Test fun `the watchdog limit is below the read error patience so silence wins first`() {
        assertTrue(LinkLivenessPolicy.SILENCE_LIMIT_MS < LinkLivenessPolicy.DIRECT_READ_ERROR_PATIENCE_MS)
    }
}
