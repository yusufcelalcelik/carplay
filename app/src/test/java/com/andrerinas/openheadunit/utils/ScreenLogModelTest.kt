package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenLogModelTest {
    private fun line(level: Char, text: String) = "12:00:00.000 $level $text"

    @Test fun `level letter is read from the ring format`() {
        assertEquals('W', ScreenLogModel.level(line('W', "x")))
        assertEquals('E', ScreenLogModel.level(line('E', "x")))
        assertEquals('?', ScreenLogModel.level("junk"))
        assertEquals('?', ScreenLogModel.level("12:00:00.000 Q x"))
    }

    @Test fun `filter ignores case and blank shows everything`() {
        val m = ScreenLogModel(10)
        m.append(listOf(line('I', "GpsLocation: first fix"), line('W', "Volume probe"), line('D', "gps again")))
        assertEquals(3, m.visible().size)
        m.filter = "  GPS "
        assertEquals(2, m.visible().size)
        m.filter = "volume"
        assertEquals(listOf(line('W', "Volume probe")), m.visible())
        m.filter = "zzz"
        assertEquals(0, m.visible().size)
    }

    @Test fun `the oldest lines are dropped beyond capacity`() {
        val m = ScreenLogModel(3)
        m.append((1..5).map { line('I', "n$it") })
        assertEquals(listOf("n3", "n4", "n5"), m.visible().map { it.substringAfterLast(' ') })
        m.clear()
        assertEquals(0, m.size)
    }

    @Test fun `overlay keeps the last lines`() {
        assertEquals(listOf("c", "d"), ScreenLogModel.lastLines(listOf("a", "b", "c", "d"), 2))
        assertEquals(listOf("a"), ScreenLogModel.lastLines(listOf("a"), 8))
    }
}
