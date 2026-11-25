package com.andrerinas.openheadunit.btstack

import org.junit.Assert.*
import org.junit.Test

class HfpAndBackoffTest {
    private class FakeChannel : BtChannel {
        override val serverChannel = 7
        override val peer = "p"
        override var closed = false
        override var onData: ((ByteArray) -> Unit)? = null
        override var onClose: (() -> Unit)? = null
        override var timeoutMs = 0L
        override val input: java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
        override val output: java.io.OutputStream = java.io.ByteArrayOutputStream()
        val written = ArrayList<String>()
        override fun write(data: ByteArray) { written.add(String(data)) }
        override fun close() { closed = true }
        fun rx(s: String) = onData!!(s.toByteArray())
    }
    private val quiet = object : BtLog { override fun log(message: String) {} }

    @Test fun slcRunsToEstablishedAndUnsolicitedResultsAreHarmless() {
        val ch = FakeChannel(); var up = 0
        val hf = HfpHandsFree(ch, quiet) { up++ }
        hf.start()
        assertEquals("AT+BRSF=0\r", ch.written.last())
        ch.rx("\r\n+BRSF: 3951\r\n\r\nOK\r\n")
        assertEquals("AT+CIND=?\r", ch.written.last())
        ch.rx("\r\n+CIND: (\"call\",(0,1))\r\n\r\nOK\r\n")
        assertEquals("AT+CIND?\r", ch.written.last())
        ch.rx("\r\n+CIND: 0,0,1,4,0,3,0\r\n\r\nOK\r\n")
        assertEquals("AT+CMER=3,0,0,1\r", ch.written.last())
        val before = ch.written.size
        ch.rx("\r\nOK\r\n+BSIR: 1\r\n+CIEV: 4,5\r\n")
        assertTrue(hf.established); assertEquals(1, up)
        ch.rx("+CIEV: 4,3\r\nRING\r\n+VGS: 5\r\nOK\r\n")
        assertEquals(before, ch.written.size)   // nothing answered, nothing sent
        assertEquals(1, up)
    }

    @Test fun partialLinesAreBuffered() {
        val ch = FakeChannel(); val hf = HfpHandsFree(ch, quiet) {}
        hf.start(); ch.rx("\r\n+BRS"); ch.rx("F: 0\r\n\r\nO"); ch.rx("K\r\n")
        assertEquals("AT+CIND=?\r", ch.written.last())
    }

    @Test fun errorDuringSlcDoesNotStallIt() {
        val ch = FakeChannel(); val hf = HfpHandsFree(ch, quiet) {}
        hf.start(); ch.rx("ERROR\r\n")
        assertEquals("AT+CIND=?\r", ch.written.last())
    }

    @Test fun gatewaySideCommandsAreAnsweredWithNoFeatures() {
        assertEquals("\r\n+BRSF: 0\r\n\r\nOK\r\n", HfpHandsFree.answer("AT+BRSF=1234"))
        assertTrue(HfpHandsFree.answer("AT+CIND=?").contains("\"callsetup\",(0-3)"))
        assertEquals("\r\n+CIND: 0,0,0,0,0,0,0\r\n\r\nOK\r\n", HfpHandsFree.answer("AT+CIND?"))
        assertEquals("\r\nOK\r\n", HfpHandsFree.answer("AT+CMER=3,0,0,1"))
        assertEquals("\r\nERROR\r\n", HfpHandsFree.answer("AT+NOSUCH"))
        val ch = FakeChannel(); HfpHandsFree(ch, quiet) {}.start()
        ch.rx("AT+BRSF=0\r")
        assertTrue(ch.written.last().contains("+BRSF: 0"))
    }

    @Test fun backoffDoublesFromTenSecondsToFiveMinutesAndResets() {
        val b = WakeBackoff()
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 300_000L, 300_000L), List(7) { b.next() })
        b.reset(); assertEquals(10_000L, b.next())
        assertEquals(300_000L, WakeBackoff().also { repeat(100) { _ -> it.next() } }.next())
    }

    @Test fun logLimiterDropsTheExcessAndReportsIt() {
        var t = 0L; val out = ArrayList<String>()
        val l = LogLimiter(3) { t }; val log = object : BtLog { override fun log(message: String) { out.add(message) } }
        repeat(10) { l.log(log) { "x" } }
        assertEquals(3, out.size)
        t = 1500; l.log(log) { "y" }
        assertEquals(listOf("x", "x", "x", "(frame log: 7 lines suppressed by the rate limit)", "y"), out)
    }

    @Test fun frameLogIsOffByDefault() { assertFalse(BtDebug.frameLog) }
}
