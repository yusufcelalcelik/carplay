package com.andrerinas.openheadunit.utils.debug

import org.junit.Assert.*
import org.junit.Test

class LogTailTest {
    @Test fun `ring long enough is returned alone`() {
        assertEquals(listOf("b", "c"), LogTail.merge(listOf("a", "b", "c"), listOf("old"), "f", 2))
    }

    @Test fun `short ring is topped up from the file with a marker`() {
        val out = LogTail.merge(listOf("r1", "r2"), listOf("f1", "f2", "f3"), "x.log", 5)
        assertEquals(5, out.size)
        assertEquals(listOf("f2", "f3"), out.take(2))
        assertTrue(out[2].contains("x.log")); assertEquals(listOf("r1", "r2"), out.drop(3))
    }

    @Test fun `no file lines leaves the ring as is`() {
        assertEquals(listOf("r"), LogTail.merge(listOf("r"), emptyList(), null, 10))
    }

    @Test fun `last lines of a file ignores a trailing newline`() {
        val f = java.io.File.createTempFile("tail", ".log"); f.deleteOnExit()
        f.writeText((1..10).joinToString("\n") { "line$it" } + "\n")
        assertEquals(listOf("line9", "line10"), LogTail.lastLines(f, 2))
        assertEquals(10, LogTail.lastLines(f, 100).size)
        assertTrue(LogTail.lastLines(java.io.File("/nonexistent/x"), 3).isEmpty())
    }

    @Test fun `a big file is read from its end and the cut line is dropped`() {
        val f = java.io.File.createTempFile("tail", ".log"); f.deleteOnExit()
        f.writeText((1..60_000).joinToString("\n") { "line-number-$it" } + "\n")
        val last = LogTail.lastLines(f, 3)
        assertEquals(listOf("line-number-59998", "line-number-59999", "line-number-60000"), last)
        val all = LogTail.lastLines(f, 1_000_000)
        assertTrue(all.first().startsWith("line-number-"))
        assertTrue(all.size < 60_000)
    }
}
