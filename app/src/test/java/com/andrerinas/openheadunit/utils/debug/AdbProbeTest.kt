package com.andrerinas.openheadunit.utils.debug

import org.junit.Assert.*
import org.junit.Test

class AdbProbeTest {
    private val sample = """
  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 00000000:15B3 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1234 1 0000 100 0 0 10 0
   1: 0100007F:13AD 00000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 1235 1 0000 100 0 0 10 0
   2: 0F01A8C0:8000 0F01A8C0:15B3 01 00000000:00000000 00:00000000 00000000  1000        0 1236 1 0000 100 0 0 10 0
   3: garbage
"""

    @Test fun `parses only listening sockets with port ip and uid`() {
        val l = AdbProbe.parseProcNetTcp(sample)
        assertEquals(2, l.size)
        assertEquals(AdbProbe.Listener("0.0.0.0", 5555, 0), l[0])
        assertEquals("root", l[0].owner)
        assertEquals(AdbProbe.Listener("127.0.0.1", 5037, 2000), l[1])
        assertEquals("shell", l[1].owner)
    }

    @Test fun `ip decoding handles v4 v6 and junk`() {
        assertEquals("192.168.1.15", AdbProbe.decodeIp("0F01A8C0"))
        assertEquals("::", AdbProbe.decodeIp("0".repeat(32)))
        assertEquals("::1", AdbProbe.decodeIp("00000000000000000000000001000000"))
        assertEquals("192.168.49.1", AdbProbe.decodeIp("0000000000000000FFFF000001 31A8C0".replace(" ", "")))
        assertNull(AdbProbe.decodeIp("xyz"))
    }

    @Test fun `cnxn packet is a valid adb header followed by the host string`() {
        val p = AdbProbe.cnxnPacket()
        val b = java.nio.ByteBuffer.wrap(p).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals("CNXN", String(p, 0, 4, Charsets.US_ASCII))
        val dataLen = b.getInt(12)
        assertEquals(24 + dataLen, p.size)
        assertEquals(b.getInt(0) xor -1, b.getInt(20))
        assertEquals(p.drop(24).sumOf { it.toInt() and 0xFF }, b.getInt(16))
    }

    @Test fun `replies are classified`() {
        assertEquals("adb", AdbProbe.classifyReply("CNXN....".toByteArray()).first)
        assertEquals("adb", AdbProbe.classifyReply("AUTH....".toByteArray()).first)
        val http = AdbProbe.classifyReply("HTTP/1.1 400 Bad".toByteArray())
        assertEquals("open", http.first); assertTrue(http.second.contains("HTTP/1.1"))
        assertEquals("open", AdbProbe.classifyReply(ByteArray(0)).first)
    }

    @Test fun `verdict names the endpoint to connect to`() {
        assertTrue(AdbProbe.verdict(emptyList()).contains("kapali"))
        assertTrue(AdbProbe.verdict(listOf("192.168.1.15:5555")).contains("adb connect"))
    }

    @Test fun `probing a closed port reports closed and a live adb-like server is recognised`() {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            try { server.accept().use { c -> c.getInputStream().read(ByteArray(64)); c.getOutputStream().write("CNXN".toByteArray() + ByteArray(20)) } } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
        val port = server.localPort
        val ok = AdbProbe.probeOne("127.0.0.1", port)
        server.close(); t.join(2000)
        assertEquals(ok.toString(), "adb", ok.state)
        assertEquals("closed", AdbProbe.probeOne("127.0.0.1", port).state)
    }
}
