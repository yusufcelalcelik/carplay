package com.andrerinas.openheadunit.utils.debug

import com.andrerinas.openheadunit.utils.LogRing
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.Socket

class DebugServerTest {
    private val actions = ArrayList<String>()
    private val actionParams = ArrayList<Map<String, String>>()
    private val backend = object : DebugBackend {
        override fun status() = mapOf("ok" to true, "speed" to mapOf("rawKmh" to 50f, "smoothedKmh" to 48.5f, "source" to "gps"))
        override fun action(name: String, params: Map<String, String>): Pair<Boolean, String> { actions += name; actionParams += params; return true to "done" }
        override fun logFiles(): List<File> = listOf(tmp)
        override fun logcat(maxLines: Int) = "logcat $maxLines"
        override fun tail(n: Int) = LogRing.since(0).second.takeLast(n)
    }
    private val tmp = File.createTempFile("fiorino_", ".log").apply { writeText("file-content\n"); deleteOnExit() }
    private val pin = "4321"
    private val server = DebugServer(backend, pin)

    @After fun stop() { server.stop(); while (LogRing.enabled) LogRing.release() }

    private fun raw(request: String): ByteArray = Socket("127.0.0.1", server.boundPort).use { c ->
        c.soTimeout = 8000
        c.getOutputStream().write(request.toByteArray()); c.getOutputStream().flush()
        c.getInputStream().readBytes()
    }
    private fun get(path: String, withPin: Boolean = true, method: String = "GET") =
        String(raw("$method $path HTTP/1.1\r\nHost: x\r\n${if (withPin) "X-Pin: $pin\r\n" else ""}\r\n"), Charsets.UTF_8)

    @Test fun `page is open but data needs the pin`() {
        assertTrue(server.start(0))
        assertTrue(get("/", false).startsWith("HTTP/1.1 200 OK"))
        assertTrue(get("/status", false).startsWith("HTTP/1.1 403 Forbidden"))
        assertTrue(get("/status?pin=0000", false).startsWith("HTTP/1.1 403"))
        val ok = get("/status?pin=$pin", false)
        assertTrue(ok.startsWith("HTTP/1.1 200")); assertTrue(ok.contains("\"smoothedKmh\":48.5"))
    }

    @Test fun `repeated wrong pins lock the right one out`() {
        assertTrue(server.start(0))
        repeat(5) { get("/status?pin=1", false) }
        assertTrue(get("/status").startsWith("HTTP/1.1 403"))
    }

    @Test fun `tail returns ring lines and honours n`() {
        assertTrue(server.start(0))
        repeat(5) { LogRing.offer(4, "line-$it") }
        val body = get("/logs/tail?n=2").substringAfter("\r\n\r\n")
        assertFalse(body.contains("line-2")); assertTrue(body.contains("line-3")); assertTrue(body.contains("line-4"))
    }

    @Test fun `actions need post and a known name`() {
        assertTrue(server.start(0))
        assertTrue(get("/action/reconnect").startsWith("HTTP/1.1 405"))
        assertTrue(get("/action/rm-rf", method = "POST").startsWith("HTTP/1.1 404"))
        val ok = get("/action/reconnect", method = "POST")
        assertTrue(ok.startsWith("HTTP/1.1 200")); assertTrue(ok.contains("\"ok\":true"))
        assertEquals(listOf("reconnect"), actions)
    }

    @Test fun `volume and mute actions carry their query to the backend`() {
        assertTrue(server.start(0))
        assertTrue(get("/action/volume?step=12", method = "POST").contains("\"ok\":true"))
        assertTrue(get("/action/volume-up", method = "POST").startsWith("HTTP/1.1 200"))
        assertTrue(get("/action/volume-down", method = "POST").startsWith("HTTP/1.1 200"))
        assertTrue(get("/action/mute?on=1", method = "POST").startsWith("HTTP/1.1 200"))
        assertTrue(get("/action/screen-log?on=0", method = "POST").startsWith("HTTP/1.1 200"))
        assertEquals(listOf("volume", "volume-up", "volume-down", "mute", "screen-log"), actions)
        assertEquals("12", actionParams[0]["step"]); assertEquals("1", actionParams[3]["on"]); assertEquals("0", actionParams[4]["on"])
        assertTrue(get("/action/volume?step=12").startsWith("HTTP/1.1 405"))
    }

    @Test fun `no route runs a shell`() {
        assertTrue(server.start(0))
        for (p in listOf("/shell", "/exec?cmd=id", "/sh", "/action/shell")) assertTrue(p, get(p).startsWith("HTTP/1.1 404") || get(p).startsWith("HTTP/1.1 405"))
    }

    @Test fun `logcat and zip are served`() {
        assertTrue(server.start(0))
        assertTrue(get("/logcat?n=7").contains("logcat 7"))
        val zip = raw("GET /logs/zip HTTP/1.1\r\nX-Pin: $pin\r\n\r\n")
        val body = zip.copyOfRange(String(zip, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4, zip.size)
        val names = ArrayList<String>()
        java.util.zip.ZipInputStream(body.inputStream()).use { z -> generateSequence { z.nextEntry }.forEach { names += it.name } }
        assertTrue(names.toString(), names.contains(tmp.name)); assertTrue(names.contains("ring.txt"))
    }

    @Test fun `stream sends backlog and then live lines as sse`() {
        assertTrue(server.start(0))
        LogRing.offer(4, "old-line")
        Socket("127.0.0.1", server.boundPort).use { c ->
            c.soTimeout = 5000
            c.getOutputStream().write("GET /logs/stream?backlog=5 HTTP/1.1\r\nX-Pin: $pin\r\n\r\n".toByteArray())
            val r = c.getInputStream().bufferedReader()
            val seen = StringBuilder()
            var sentLive = false
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline && !seen.contains("live-line")) {
                val line = r.readLine() ?: break
                seen.append(line).append('\n')
                if (line.startsWith(": stream open") && !sentLive) { sentLive = true; LogRing.offer(4, "live-line") }
            }
            assertTrue(seen.toString(), seen.contains("text/event-stream"))
            assertTrue(seen.toString(), seen.contains("data: ") && seen.contains("old-line"))
            assertTrue(seen.toString(), seen.contains("data:") && seen.contains("live-line"))
        }
        // the finished client frees its slot
        val until = System.currentTimeMillis() + 3000
        while (server.activeStreams > 0 && System.currentTimeMillis() < until) Thread.sleep(50)
        assertEquals(0, server.activeStreams)
    }

    @Test fun `an oversized header gets no data and the server keeps serving`() {
        assertTrue(server.start(0))
        LogRing.offer(4, "secret-line")
        val big = "A".repeat(20_000)
        val reply = try { String(raw("GET /logs/tail HTTP/1.1\r\nX-Pin: $pin\r\nX-Big: $big\r\n\r\n")) } catch (_: java.io.IOException) { "" }
        assertFalse(reply.contains("secret-line"))
        assertTrue(get("/").startsWith("HTTP/1.1 200"))
    }

    @Test fun `stop closes the port and releases the ring`() {
        assertTrue(server.start(0)); assertTrue(LogRing.enabled)
        server.stop()
        assertFalse(server.running); assertFalse(LogRing.enabled)
    }

    @Test fun `extension gets the body after the pin check`() {
        var seen = ""
        val ext = object : DebugExtension {
            override fun handle(req: DebugRequest, input: java.io.InputStream): DebugResponse? {
                if (req.path != "/ota/x") return null
                seen = String(input.readNBytes(req.headers["content-length"]!!.toInt())) + req.query["name"]
                return DebugResponse(200, "{\"ok\":true}")
            }
        }
        val s = DebugServer(backend, pin, ext)
        try {
            assertTrue(s.start(0))
            fun post(withPin: Boolean) = String(Socket("127.0.0.1", s.boundPort).use { c ->
                c.soTimeout = 8000
                c.getOutputStream().write("POST /ota/x?name=n HTTP/1.1\r\nHost: x\r\n${if (withPin) "X-Pin: $pin\r\n" else ""}Content-Length: 5\r\n\r\nhello".toByteArray())
                c.getInputStream().readBytes()
            })
            assertTrue(post(false).startsWith("HTTP/1.1 403"))
            assertEquals("", seen)
            assertTrue(post(true).startsWith("HTTP/1.1 200"))
            assertEquals("hellon", seen)
        } finally { s.stop() }
    }
}
