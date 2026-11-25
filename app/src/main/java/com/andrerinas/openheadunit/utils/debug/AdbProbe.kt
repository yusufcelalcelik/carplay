package com.andrerinas.openheadunit.utils.debug

import com.andrerinas.openheadunit.utils.AppLog
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import com.andrerinas.openheadunit.utils.useSocket

/**
 * Finds out whether this unit has adb reachable over TCP, so a Mac can `adb connect` to it without
 * the (single, phone-occupied) USB port. Looks at the properties that switch it on, at which TCP
 * ports are in LISTEN state and who owns them, and tries to connect to the usual ports with an
 * adb CNXN handshake. Reads only; opens only outgoing connections to the unit itself.
 */
object AdbProbe {
    /** Ports adb is known to use; the vendor service "adbec" is unidentified, so listeners are probed too. */
    val FIXED_PORTS = listOf(5555, 5037, 5554, 5556, 5557)
    const val CONNECT_TIMEOUT_MS = 400
    const val MAX_EXTRA_PORTS = 16
    private const val OWN_PORT = 8765

    val PROPERTIES = listOf(
        "service.adb.tcp.port", "persist.adb.tcp.port", "init.svc.adbd", "init.svc.adbec", "service.adbec.enable",
        "ro.adb.secure", "ro.debuggable", "ro.secure", "sys.usb.config", "persist.sys.usb.config", "sys.usb.state",
        "sys.rkadb.root", "ro.build.type", "ro.build.fingerprint",
    )

    data class Listener(val ip: String, val port: Int, val uid: Int) {
        val owner: String get() = when (uid) { 0 -> "root"; 1000 -> "system"; 2000 -> "shell"; else -> "uid$uid" }
    }

    data class Result(val host: String, val port: Int, val state: String, val detail: String) {
        val adb: Boolean get() = state == "adb"
        fun toMap(): Map<String, Any?> = mapOf("host" to host, "port" to port, "state" to state, "detail" to detail)
    }

    data class Report(
        val atMs: Long, val properties: Map<String, String>, val listeners: List<Listener>, val results: List<Result>,
    ) {
        val adbEndpoints: List<String> get() = results.filter { it.adb }.map { "${it.host}:${it.port}" }
        val verdict: String get() = verdict(adbEndpoints)
        fun toMap(): Map<String, Any?> = mapOf(
            "verdict" to verdict,
            "adbEndpoints" to adbEndpoints,
            "ageMs" to (System.currentTimeMillis() - atMs),
            "properties" to properties,
            "listeners" to listeners.map { mapOf("ip" to it.ip, "port" to it.port, "owner" to it.owner) },
            "probes" to results.filter { it.state != "closed" }.map { it.toMap() },
            "closedCount" to results.count { it.state == "closed" },
        )
    }

    @Volatile var last: Report? = null
        private set

    fun verdict(endpoints: List<String>): String =
        if (endpoints.isEmpty()) "adb TCP erisilemiyor (kapali)"
        else "adb TCP acik: " + endpoints.joinToString(", ") + " -> bilgisayardan: adb connect <ip>:<port>"

    // --- pure helpers ---

    /** LISTEN entries (state 0A) of /proc/net/tcp or tcp6 text. Malformed lines are skipped. */
    fun parseProcNetTcp(text: String): List<Listener> = text.lineSequence().drop(1).mapNotNull { line ->
        val f = line.trim().split(Regex("\\s+"))
        if (f.size < 8 || f[3] != "0A") return@mapNotNull null
        val local = f[1].split(':')
        if (local.size != 2) return@mapNotNull null
        val port = local[1].toIntOrNull(16) ?: return@mapNotNull null
        val ip = decodeIp(local[0]) ?: return@mapNotNull null
        val uid = f[7].toIntOrNull() ?: return@mapNotNull null
        Listener(ip, port, uid)
    }.toList()

    fun decodeIp(hex: String): String? = when (hex.length) {
        8 -> hex.chunked(2).map { it.toIntOrNull(16) ?: return null }.reversed().joinToString(".")
        32 -> when {
            hex.all { it == '0' } -> "::"
            hex == "00000000000000000000000001000000" -> "::1"
            hex.startsWith("0000000000000000FFFF0000", ignoreCase = true) -> decodeIp(hex.substring(24))
            else -> "ipv6"
        }
        else -> null
    }

    /** An adb CNXN message for host "host::" (24 byte header + payload), as sent by the adb client. */
    fun cnxnPacket(): ByteArray {
        val payload = "host::\u0000".toByteArray(Charsets.US_ASCII)
        val cmd = 0x4e584e43 // "CNXN"
        val header = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.putInt(cmd).putInt(0x01000001).putInt(4096).putInt(payload.size)
            .putInt(payload.sumOf { it.toInt() and 0xFF }).putInt(cmd xor -1)
        return header.array() + payload
    }

    /** "adb" for CNXN/AUTH answers, otherwise "open" with what it said. */
    fun classifyReply(reply: ByteArray): Pair<String, String> {
        if (reply.size >= 4) {
            val tag = String(reply, 0, 4, Charsets.US_ASCII)
            if (tag == "CNXN") return "adb" to "adbd answered CNXN (no authentication asked)"
            if (tag == "AUTH") return "adb" to "adbd answered AUTH (authentication required)"
        }
        val text = String(reply, Charsets.ISO_8859_1).filter { it.code in 32..126 }.take(60)
        return "open" to if (reply.isEmpty()) "connected, no answer" else "not adb: \"$text\""
    }

    // --- runner ---

    fun ownIpv4(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    } catch (_: Exception) { emptyList() }

    fun readListeners(): List<Listener> = listOf("/proc/net/tcp", "/proc/net/tcp6").flatMap {
        try { parseProcNetTcp(java.io.File(it).readText()) } catch (_: Exception) { emptyList() }
    }.distinctBy { it.ip to it.port }

    fun probeOne(host: String, port: Int): Result = try {
        Socket().useSocket { s ->
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            s.soTimeout = 700
            try { s.getOutputStream().apply { write(cnxnPacket()); flush() } } catch (_: Exception) {}
            val buf = ByteArray(64)
            val n = try { s.getInputStream().read(buf) } catch (_: java.net.SocketTimeoutException) { 0 } catch (_: Exception) { 0 }
            val (state, detail) = classifyReply(if (n > 0) buf.copyOf(n) else ByteArray(0))
            Result(host, port, state, detail)
        }
    } catch (e: java.net.ConnectException) {
        Result(host, port, "closed", e.message ?: "refused")
    } catch (e: Exception) {
        Result(host, port, "closed", e.javaClass.simpleName)
    }

    /** Blocking, a few hundred ms to a few seconds. Logs a summary and keeps it in [last]. */
    fun run(propertyReader: (String) -> String = { runCatching { com.andrerinas.openheadunit.utils.SystemProperties.get(it, "") ?: "" }.getOrDefault("") }): Report {
        val props = PROPERTIES.associateWith(propertyReader).filterValues { it.isNotEmpty() }
        val listeners = readListeners()
        val own = ownIpv4()
        val extra = listeners.filter { it.port != OWN_PORT && it.port !in FIXED_PORTS && (it.uid == 0 || it.uid == 1000 || it.uid == 2000) }
            .map { it.port }.distinct().take(MAX_EXTRA_PORTS)
        val results = ArrayList<Result>()
        for (host in listOf("127.0.0.1") + own) for (port in FIXED_PORTS) results += probeOne(host, port)
        for (port in extra) results += probeOne("127.0.0.1", port)
        val report = Report(System.currentTimeMillis(), props, listeners, results)
        last = report
        AppLog.i("AdbProbe: ${report.verdict}")
        AppLog.i("AdbProbe: properties " + props.entries.joinToString(" ") { "${it.key}=${it.value}" })
        AppLog.i("AdbProbe: listening TCP ports " + listeners.joinToString(" ") { "${it.ip}:${it.port}(${it.owner})" })
        results.filter { it.state != "closed" }.forEach { AppLog.i("AdbProbe: ${it.host}:${it.port} ${it.state} ${it.detail}") }
        return report
    }
}
