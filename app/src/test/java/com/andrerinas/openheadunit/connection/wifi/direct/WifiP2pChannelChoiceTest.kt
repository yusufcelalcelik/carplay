package com.andrerinas.openheadunit.connection.wifi.direct

import com.andrerinas.openheadunit.connection.wifi.direct.WifiP2pOperatingChannelPolicy.ApObservation
import org.junit.Assert.*
import org.junit.Test

class WifiP2pChannelChoiceTest {
    private fun ap(channel: Int, rssi: Int) = ApObservation(2407 + channel * 5, rssi)
    private fun choose(vararg aps: ApObservation) = WifiP2pOperatingChannelPolicy.leastCrowded24GhzChannel(aps.toList())

    @Test fun `an empty scan answers 6`() {
        assertEquals(6, choose())
    }

    @Test fun `5 GHz and unreadable results are ignored`() {
        assertEquals(6, choose(ApObservation(5180, -30), ApObservation(0, -30), ApObservation(2484, -30)))
    }

    @Test fun `channel numbers come from the frequency`() {
        assertEquals(1, WifiP2pOperatingChannelPolicy.channel24For(2412))
        assertEquals(6, WifiP2pOperatingChannelPolicy.channel24For(2437))
        assertEquals(13, WifiP2pOperatingChannelPolicy.channel24For(2472))
        assertEquals(0, WifiP2pOperatingChannelPolicy.channel24For(2484))
        assertEquals(0, WifiP2pOperatingChannelPolicy.channel24For(2413))
        assertEquals(0, WifiP2pOperatingChannelPolicy.channel24For(5180))
    }

    @Test fun `ties answer 6 first, then 1, then 11`() {
        // One AP on channel 3 overlaps 1 (|2|) and 6 (|3|) but not 11: 11 is the emptiest.
        assertEquals(11, choose(ap(3, -50)))
        // One AP on channel 9 overlaps 6 and 11 but not 1.
        assertEquals(1, choose(ap(9, -50)))
        // Equal load on all three -> 6.
        assertEquals(6, choose(ap(1, -60), ap(6, -60), ap(11, -60)))
    }

    @Test fun `a crowded 6 sends the group to 1 or 11`() {
        assertEquals(1, choose(ap(6, -40), ap(6, -50), ap(11, -45)))
        assertEquals(11, choose(ap(6, -40), ap(6, -50), ap(1, -45)))
    }

    @Test fun `the strongest neighbour counts most`() {
        // 1 holds a loud AP, 11 a faint one, 6 a middling one: 11 wins.
        assertEquals(11, choose(ap(1, -35), ap(6, -60), ap(11, -85)))
    }

    @Test fun `overlap reaches exactly four channels`() {
        val s = WifiP2pOperatingChannelPolicy.crowding24Ghz(listOf(ap(2, -50)))
        assertEquals(50, s[1]); assertEquals(50, s[6]); assertEquals(0, s[11])
        val s2 = WifiP2pOperatingChannelPolicy.crowding24Ghz(listOf(ap(10, -50)))
        assertEquals(0, s2[1]); assertEquals(50, s2[6]); assertEquals(50, s2[11])
        val s3 = WifiP2pOperatingChannelPolicy.crowding24Ghz(listOf(ap(5, -50)))
        assertEquals(50, s3[1]); assertEquals(50, s3[6]); assertEquals(0, s3[11])
    }

    @Test fun `a very weak signal weighs nothing and the choice is a valid channel`() {
        assertEquals(6, choose(ap(6, -100), ap(1, -120)))
        assertTrue(choose(ap(6, -10), ap(1, -10), ap(11, -10)) in listOf(1, 6, 11))
    }
}
