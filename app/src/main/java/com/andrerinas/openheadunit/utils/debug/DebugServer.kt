package com.andrerinas.openheadunit.utils.debug

import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.LogRing
import com.andrerinas.openheadunit.utils.LogViewerAuth
import com.andrerinas.openheadunit.utils.useSocket
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What the server needs from the app. Implemented over Android in [AndroidDebugBackend], faked in tests. */
interface DebugBackend {
    fun status(): Map<String, Any?>
    /** @return (ok, message). Only names in [DebugServer.ACTIONS] are ever passed; [params] is the query string. */
    fun action(name: String, params: Map<String, String> = emptyMap()): Pair<Boolean, String>
    fun logFiles(): List<File>
    fun logcat(maxLines: Int): String
    /** The newest [n] log lines, older ones read from the log files when the in-memory ring is short. */
    fun tail(n: Int): List<String>
}

/**
 * Plain HTTP debug server for a head unit that has no usable adb: PIN protected, read-mostly,
 * runs no shell and no caller-chosen command. Binds every interface (Wi-Fi station, hotspot and the
 * Wi-Fi Direct group `p2p-*`, including ones that appear after it started).
 */
class DebugServer(private val backend: DebugBackend, private val pin: String, private val extension: DebugExtension? = null) {
    companion object {
        const val PORT = 8765
        val ACTIONS = listOf("reconnect", "restart-wifi-direct", "transfer-logs", "adb-probe",
            "volume", "volume-up", "volume-down", "mute", "screen-log", "screen-log-open", "overlay-permission")
        private const val READ_DEADLINE_MS = 5000L
        private const val MAX_STREAMS = 3
        private const val HEARTBEAT_MS = 15_000L
        private const val POLL_MS = 300L
    }

    private val auth = LogViewerAuth(pin)
    @Volatile private var socket: ServerSocket? = null
    private val streams = AtomicInteger(0)
    private val requests = AtomicInteger(0)
    private val pool = ThreadPoolExecutor(8, 8, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(16)) { r ->
        Thread(r, "DebugServer").apply { isDaemon = true }
    }

    val running: Boolean get() = socket != null
    val boundPort: Int get() = socket?.localPort ?: PORT
    val activeStreams: Int get() = streams.get()
    val requestCount: Int get() = requests.get()

    @Synchronized
    fun start(port: Int = PORT): Boolean {
        if (socket != null) return true
        val s = try {
            ServerSocket().apply { reuseAddress = true; soTimeout = 1000; bind(InetSocketAddress(port)) } // wildcard: all interfaces
        } catch (e: Exception) {
            AppLog.w("DebugServer: could not open port $port: ${e.message}")
            return false
        }
        LogRing.acquire()
        socket = s
        pool.allowCoreThreadTimeOut(true)
        Thread({ acceptLoop(s) }, "DebugServer-accept").apply { isDaemon = true }.start()
        AppLog.i("DebugServer: listening on port ${s.localPort}")
        return true
    }

    @Synchronized
    fun stop() {
        val s = socket ?: return
        socket = null
        LogRing.release()
        try { s.close() } catch (_: Exception) {}
        AppLog.i("DebugServer: stopped")
    }

    private fun acceptLoop(s: ServerSocket) {
        try {
            while (socket === s) {
                val client = try { s.accept() } catch (_: java.net.SocketTimeoutException) { continue } catch (_: Exception) { break }
                try { pool.execute { handle(client) } } catch (_: Exception) { try { client.close() } catch (_: Exception) {} }
            }
        } finally {
            if (socket === s) stop()
        }
    }

    /** The request line and headers (at most [DebugHttp.MAX_HEAD_BYTES], at most [READ_DEADLINE_MS]), or null. */
    private fun readHead(c: Socket): List<String>? {
        val input = c.getInputStream()
        val end = System.nanoTime() + READ_DEADLINE_MS * 1_000_000L
        val head = java.io.ByteArrayOutputStream()
        var newlines = 0
        while (true) {
            val remainingMs = (end - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) return null
            c.soTimeout = remainingMs.toInt().coerceAtLeast(1)
            val b = input.read()
            if (b < 0) break
            if (head.size() >= DebugHttp.MAX_HEAD_BYTES) return null
            head.write(b)
            if (b == '\n'.code) { if (++newlines == 2) break } else if (b != '\r'.code) newlines = 0
        }
        return String(head.toByteArray(), Charsets.ISO_8859_1).split('\n').map { it.trimEnd('\r') }
    }

    private fun handle(client: Socket) = client.useSocket { c ->
        try {
            requests.incrementAndGet()
            val lines = try { readHead(c) } catch (_: java.net.SocketTimeoutException) { return }
            if (lines == null) return text(c, 431, "Header too large")
            val req = DebugHttp.parse(lines) ?: return text(c, 400, "Bad request")
            if (req.path == "/" && (req.method == "GET" || req.method == "HEAD")) return reply(c, 200, "text/html; charset=utf-8", DebugPage.HTML)
            if (!auth.check(DebugHttp.pinAttempt(req), System.nanoTime() / 1_000_000)) return text(c, 403, "PIN gerekli / PIN required")
            route(c, req)
        } catch (_: java.io.IOException) {
            // The client went away.
        } catch (e: Exception) {
            AppLog.w("DebugServer: request failed: ${e.javaClass.simpleName}: ${e.message}")
            try { text(c, 500, "Internal error") } catch (_: Exception) {}
        }
    }

    private fun route(c: Socket, req: DebugRequest) {
        val path = req.path.trimEnd('/').ifEmpty { "/" }
        if (path.startsWith("/action/")) {
            if (req.method != "POST") return text(c, 405, "POST only", "Allow: POST\r\n")
            val name = path.removePrefix("/action/")
            if (name !in ACTIONS) return text(c, 404, "Unknown action. Known: ${ACTIONS.joinToString()}")
            val (ok, message) = backend.action(name, req.query)
            return reply(c, 200, "application/json; charset=utf-8", DebugHttp.Json.render(mapOf("action" to name, "ok" to ok, "message" to message)))
        }
        extension?.let { ext ->
            c.soTimeout = 60_000 // uploads stream a large body
            ext.handle(req, c.getInputStream())?.let { return reply(c, it.code, it.type, it.body) }
        }
        if (req.method != "GET" && req.method != "HEAD") return text(c, 405, "GET only", "Allow: GET\r\n")
        when (path) {
            "/status" -> reply(c, 200, "application/json; charset=utf-8", DebugHttp.Json.render(backend.status()))
            "/logs/tail" -> reply(c, 200, "text/plain; charset=utf-8", backend.tail(req.int("n", 200, 1..5000)).joinToString("\n") + "\n")
            "/logs/stream" -> stream(c, req)
            "/logs/zip" -> zip(c)
            "/logcat" -> reply(c, 200, "text/plain; charset=utf-8", backend.logcat(req.int("n", 2000, 1..20000)))
            else -> text(c, 404, "Not found")
        }
    }

    private fun stream(c: Socket, req: DebugRequest) {
        if (streams.incrementAndGet() > MAX_STREAMS) { streams.decrementAndGet(); return text(c, 503, "Too many streams") }
        try {
            val out = c.getOutputStream()
            val input = c.getInputStream()
            out.write(DebugHttp.head(200, DebugHttp.Sse.CONTENT_TYPE, null, "X-Accel-Buffering: no\r\n").toByteArray(Charsets.ISO_8859_1))
            var seq = LogRing.since(0).first
            // Backlog first: the newest lines, so a fresh stream is not empty.
            val backlog = req.int("backlog", 50, 0..2000)
            if (backlog > 0) backend.tail(backlog).forEach { out.write(DebugHttp.Sse.event(it).toByteArray(Charsets.UTF_8)) }
            out.write(DebugHttp.Sse.comment("stream open").toByteArray()); out.flush()
            var lastWrite = System.nanoTime()
            while (running) {
                // The client sends nothing after its request, so a read that returns means it hung up.
                c.soTimeout = 1
                try { if (input.read() < 0) break } catch (_: java.net.SocketTimeoutException) {}
                val (newest, lines) = LogRing.since(seq)
                if (lines.isNotEmpty()) {
                    val sb = StringBuilder()
                    var id = newest - lines.size
                    for (l in lines) sb.append(DebugHttp.Sse.event(l, ++id))
                    out.write(sb.toString().toByteArray(Charsets.UTF_8)); out.flush()
                    lastWrite = System.nanoTime()
                } else if ((System.nanoTime() - lastWrite) / 1_000_000 >= HEARTBEAT_MS) {
                    out.write(DebugHttp.Sse.comment("hb").toByteArray()); out.flush()
                    lastWrite = System.nanoTime()
                }
                seq = newest
                Thread.sleep(POLL_MS)
            }
        } catch (_: java.io.IOException) {
        } catch (_: InterruptedException) {
        } finally {
            streams.decrementAndGet()
        }
    }

    private fun zip(c: Socket) {
        val out = c.getOutputStream()
        out.write(DebugHttp.head(200, "application/zip", null,
            "Content-Disposition: attachment; filename=\"fiorino-logs.zip\"\r\n").toByteArray(Charsets.ISO_8859_1))
        ZipOutputStream(NoClose(out)).use { z ->
            val files = backend.logFiles().filter { it.isFile }
            for (f in files) {
                z.putNextEntry(ZipEntry(f.name).apply { time = f.lastModified() })
                try { f.inputStream().use { it.copyTo(z) } } catch (_: java.io.IOException) {}
                z.closeEntry()
            }
            z.putNextEntry(ZipEntry("ring.txt"))
            z.write(LogRing.since(0).second.joinToString("\n").toByteArray(Charsets.UTF_8))
            z.closeEntry()
        }
        out.flush()
    }

    private class NoClose(private val o: OutputStream) : OutputStream() {
        override fun write(b: Int) = o.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = o.write(b, off, len)
        override fun flush() = o.flush()
        override fun close() = o.flush()
    }

    private fun text(c: Socket, code: Int, body: String, extra: String = "") = reply(c, code, "text/plain; charset=utf-8", body, extra)

    private fun reply(c: Socket, code: Int, type: String, body: String, extra: String = "") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        c.getOutputStream().apply {
            write(DebugHttp.head(code, type, bytes.size.toLong(), extra).toByteArray(Charsets.ISO_8859_1))
            write(bytes); flush()
        }
    }
}
