package com.andrerinas.openheadunit.aap

import org.junit.Assert.*
import org.junit.Test

class VideoArrivalMonitorTest {
    @Test fun `reports p95 and max gap once per window`() {
        val m = VideoArrivalMonitor(windowMs = 5000)
        var now = 0L
        var report: VideoArrivalMonitor.Report? = null
        // 99 frames 33 ms apart, then one 400 ms gap, then enough to close the window.
        repeat(99) { now += 33; assertNull(m.onMessage(true, 0, now, 2, 0)) }
        now += 400; assertNull(m.onMessage(true, 0, now, 3, 0))
        now = 6000; report = m.onMessage(false, 0, now, 1, 0)
        assertNotNull(report)
        report!!
        assertEquals(100 - 1, report.gapCount)
        assertEquals(33L, report.gapP95Ms)
        assertEquals(400L, report.gapMaxMs)
        assertEquals(3, report.queuePeak)
        assertEquals(1, report.queueNow)
    }

    @Test fun `a window reports only its own gaps and sheds`() {
        val m = VideoArrivalMonitor(windowMs = 1000)
        m.onMessage(true, 0, 0, 0, 5)
        m.onMessage(true, 0, 900, 0, 7)
        val first = m.onMessage(true, 0, 1000, 0, 9)!!
        assertEquals(900L, first.gapMaxMs)
        assertEquals(4L, first.shedInWindow)
        assertEquals(9L, first.shedTotal)
        m.onMessage(true, 0, 1010, 0, 9)
        val second = m.onMessage(true, 0, 2000, 0, 9)!!
        assertEquals(0L, second.shedInWindow)
        assertEquals(990L, second.gapMaxMs)
    }

    @Test fun `other traffic never counts as a video gap and an idle window reports zero`() {
        val m = VideoArrivalMonitor(windowMs = 1000)
        m.onMessage(false, 0, 100, 0, 0)
        val r = m.onMessage(false, 0, 1200, 0, 0)!!
        assertEquals(0, r.gapCount); assertEquals(0L, r.gapP95Ms); assertEquals(0L, r.gapMaxMs)
    }

    @Test fun `the dispatch time is taken off the arrival`() {
        val m = VideoArrivalMonitor(windowMs = 1000)
        m.onMessage(true, 0, 100, 0, 0)
        m.onMessage(true, 50, 250, 0, 0)   // arrived at 200
        val r = m.onMessage(false, 0, 1200, 0, 0)!!
        assertEquals(100L, r.gapMaxMs)
    }

    @Test fun `huge gaps land in the last bucket but the maximum stays exact`() {
        val m = VideoArrivalMonitor(windowMs = 100_000)
        m.onMessage(true, 0, 0, 0, 0)
        m.onMessage(true, 0, 9_000, 0, 0)
        val r = m.onMessage(false, 0, 100_000, 0, 0)!!
        assertEquals(9_000L, r.gapMaxMs)
        assertEquals(9_000L, r.gapP95Ms)
        assertTrue(r.toString().contains("p95=9000ms max=9000ms"))
    }
}
