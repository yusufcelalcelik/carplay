package com.andrerinas.openheadunit.btstack

import org.junit.Assert.*
import org.junit.Test

class ConsoleTest {
    private class Fake : DebugConsoleBackend {
        var sink: ((String) -> Unit)? = null
        var unsubscribed = false
        val ran = ArrayList<String>()
        override fun status() = listOf("state ok")
        override fun tail(n: Int) = (1..n).map { "line $it" }
        override fun logcat(n: Int) = listOf("logcat $n")
        override fun actions() = listOf("wake", "restart")
        override fun action(name: String): String { ran.add(name); return "did $name" }
        override fun subscribe(sink: (String) -> Unit): () -> Unit { this.sink = sink; return { unsubscribed = true } }
    }

    private fun session(f: Fake, out: StringBuilder) = DebugConsoleSession(f) { out.append(it) }

    @Test fun pingStatusAndPrompt() {
        val out = StringBuilder(); val s = session(Fake(), out)
        s.onBytes("ping\rstatus\r".toByteArray())
        assertTrue(out.contains("pong\r\n")); assertTrue(out.contains("state ok\r\n"))
        assertEquals(2, Regex("fiorino> ").findAll(out).count())
    }

    @Test fun crlfAndLfEndOneLineEachAndBackspaceEdits() {
        val out = StringBuilder(); val s = session(Fake(), out)
        s.onBytes("pinx\bg\r\n".toByteArray())
        s.onBytes("ping\n".toByteArray())
        assertEquals(2, Regex("pong").findAll(out).count())
        assertFalse(out.contains("unknown"))
    }

    @Test fun tailIsBoundedAndDefaults() {
        val out = StringBuilder(); val s = session(Fake(), out)
        s.onBytes("tail 3\r".toByteArray())
        assertTrue(out.contains("line 3")); assertFalse(out.contains("line 4")); assertTrue(out.contains("-- 3 lines"))
        out.setLength(0); s.onBytes("tail 999999\r".toByteArray())
        assertTrue(out.contains("-- ${DebugConsoleSession.MAX_N} lines"))
    }

    @Test fun followStreamsUntilStop() {
        val f = Fake(); val out = StringBuilder(); val s = session(f, out)
        s.onBytes("follow\r".toByteArray())
        f.sink!!("live one"); assertTrue(out.contains("live one"))
        s.onBytes("ping\r".toByteArray()); assertTrue(out.contains("following; type 'stop' first"))
        s.onBytes("stop\r".toByteArray())
        assertTrue(f.unsubscribed); assertTrue(out.contains("stopped"))
    }

    @Test fun closingTheSessionUnsubscribes() {
        val f = Fake(); val s = session(f, StringBuilder())
        s.run("follow"); s.close(); assertTrue(f.unsubscribed)
    }

    @Test fun onlyListedActionsRun() {
        val f = Fake(); val out = StringBuilder(); val s = session(f, out)
        s.run("action wake"); s.run("action rm -rf /"); s.run("action")
        assertEquals(listOf("wake"), f.ran)
        assertTrue(out.contains("unknown action 'rm'")); assertTrue(out.contains("actions: wake, restart"))
    }

    @Test fun unknownCommandAndLongLinesAreHandled() {
        val out = StringBuilder(); val s = session(Fake(), out)
        s.run("sh -c id"); assertTrue(out.contains("unknown command 'sh'"))
    }

    @Test fun sdpHasSerialPortRecordOnItsOwnChannel() {
        val r = SdpRecords.serialPort(3, 9)
        assertTrue(Sdp.uuid16(0x1101) in r.uuids)
        assertEquals(listOf(9), Sdp.rfcommChannels(r.attributes[Sdp.ATTR_PROTOCOLS]!!))
        assertEquals("Fiorino Debug", (r.attributes[Sdp.ATTR_NAME] as De.Text).value)
    }
}
