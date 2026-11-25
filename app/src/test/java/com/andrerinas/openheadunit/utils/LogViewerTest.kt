package com.andrerinas.openheadunit.utils

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LogViewerTest {
    @After fun reset() { while (LogRing.enabled) LogRing.release() }

    @Test fun `ring ignores lines while off`() {
        LogRing.offer(4, "x")
        assertTrue(LogRing.since(0).second.isEmpty())
    }

    @Test fun `ring returns only lines after the sequence`() {
        LogRing.acquire()
        LogRing.offer(4, "a"); LogRing.offer(5, "b"); LogRing.offer(6, "c")
        val (seq, all) = LogRing.since(0)
        assertEquals(3L, seq); assertEquals(3, all.size)
        val (_, tail) = LogRing.since(2)
        assertEquals(1, tail.size); assertTrue(tail[0].endsWith("E c"))
        assertTrue(LogRing.since(3).second.isEmpty())
    }

    @Test fun `ring is bounded and keeps the newest`() {
        LogRing.acquire()
        repeat(LogRing.CAPACITY + 10) { LogRing.offer(4, "l$it") }
        val (seq, lines) = LogRing.since(0)
        assertEquals(LogRing.CAPACITY, lines.size)
        assertEquals((LogRing.CAPACITY + 10).toLong(), seq)
        assertTrue(lines.last().endsWith("l${LogRing.CAPACITY + 9}"))
    }

    @Test fun `wrong pin locks out even the right pin`() {
        val auth = LogViewerAuth("123456")
        repeat(LogViewerAuth.MAX_FAILURES) { assertFalse(auth.check("000000", 1000L)) }
        assertFalse(auth.check("123456", 2000L))
        assertTrue(auth.check("123456", 1000L + LogViewerAuth.LOCKOUT_MS + 1))
    }

    @Test fun `right pin passes and null fails`() {
        val auth = LogViewerAuth("123456")
        assertTrue(auth.check("123456", 0L))
        assertFalse(auth.check(null, 0L))
    }
}
