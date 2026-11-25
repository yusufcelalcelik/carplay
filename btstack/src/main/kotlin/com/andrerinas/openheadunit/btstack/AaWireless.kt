package com.andrerinas.openheadunit.btstack

import java.io.ByteArrayOutputStream

/** The Android Auto wireless-projection framing: [u16 payload length BE][u16 message type BE][protobuf payload]. */
object AaFraming {
    const val HEADER = 4
    fun frame(type: Int, payload: ByteArray): ByteArray {
        require(payload.size <= 0xFFFF)
        return Bytes.concat(Bytes.putBe16(payload.size), Bytes.putBe16(type), payload)
    }

    /** Splits whatever has accumulated in [buf] into complete frames; leaves the remainder in [buf]. */
    fun drain(buf: ByteArrayOutputStream): List<Pair<Int, ByteArray>> {
        val all = buf.toByteArray()
        val out = ArrayList<Pair<Int, ByteArray>>()
        var o = 0
        while (o + HEADER <= all.size) {
            val len = Bytes.be16(all, o)
            if (o + HEADER + len > all.size) break
            out.add(Pair(Bytes.be16(all, o + 2), all.copyOfRange(o + HEADER, o + HEADER + len)))
            o += HEADER + len
        }
        buf.reset()
        buf.write(all, o, all.size - o)
        return out
    }
}

object AaType {
    const val START_REQUEST = 1
    const val INFO_REQUEST = 2
    const val INFO_RESPONSE = 3
    const val VERSION_REQUEST = 4
    const val VERSION_RESPONSE = 5
    const val CONNECT_STATUS = 6
    const val START_RESPONSE = 7
    const val PING_REQUEST = 8
    const val PING_RESPONSE = 9

    fun name(t: Int) = when (t) {
        1 -> "WifiStartRequest"; 2 -> "WifiInfoRequest"; 3 -> "WifiInfoResponse"; 4 -> "WifiVersionRequest"
        5 -> "WifiVersionResponse"; 6 -> "WifiConnectStatus"; 7 -> "WifiStartResponse"
        8 -> "PingRequest"; 9 -> "PingResponse"; 10 -> "ConnectionRejection"; 11 -> "SetupInfo"
        else -> "type$t"
    }
}

/** Just enough protobuf (proto2 wire format) for the handful of flat messages the handshake uses. */
object MiniProto {
    class Writer {
        private val out = ByteArrayOutputStream()
        fun varint(field: Int, v: Long): Writer { tag(field, 0); rawVarint(v); return this }
        fun string(field: Int, s: String): Writer { val b = s.toByteArray(Charsets.UTF_8); tag(field, 2); rawVarint(b.size.toLong()); out.write(b); return this }
        fun bytes(field: Int, b: ByteArray): Writer { tag(field, 2); rawVarint(b.size.toLong()); out.write(b); return this }
        private fun tag(field: Int, wire: Int) = rawVarint(((field shl 3) or wire).toLong())
        private fun rawVarint(v0: Long) { var v = v0; while (v and 0x7F.inv().toLong() != 0L) { out.write(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }; out.write(v.toInt()) }
        fun build(): ByteArray = out.toByteArray()
    }

    sealed class Field(val number: Int) {
        class Varint(n: Int, val value: Long) : Field(n)
        class Bytes(n: Int, val value: ByteArray) : Field(n) { val text: String get() = String(value, Charsets.UTF_8) }
    }

    fun parse(b: ByteArray): List<Field> {
        val out = ArrayList<Field>()
        var o = 0
        fun varint(): Long { var r = 0L; var s = 0; while (true) { val x = b[o++].toInt() and 0xFF; r = r or ((x and 0x7F).toLong() shl s); if (x and 0x80 == 0) return r; s += 7 } }
        try {
            while (o < b.size) {
                val tag = varint().toInt()
                val f = tag shr 3
                when (tag and 7) {
                    0 -> out.add(Field.Varint(f, varint()))
                    2 -> { val n = varint().toInt(); out.add(Field.Bytes(f, b.copyOfRange(o, o + n))); o += n }
                    1 -> { out.add(Field.Varint(f, Bytes.u8(b, o).toLong())); o += 8 }
                    5 -> { out.add(Field.Varint(f, Bytes.u8(b, o).toLong())); o += 4 }
                    else -> return out
                }
            }
        } catch (e: IndexOutOfBoundsException) { /* truncated: return what was read */ }
        return out
    }

    /** One-line rendering of a message for logs: strings shown as text when printable, signed varints as given. */
    fun render(b: ByteArray): String = parse(b).joinToString(" ") { f ->
        when (f) {
            is Field.Varint -> "${f.number}=${f.value}"
            is Field.Bytes -> {
                val t = f.text
                if (t.isNotEmpty() && t.all { it.code in 32..126 }) "${f.number}=\"$t\"" else "${f.number}=hex(${Bytes.hex(f.value)})"
            }
        }
    }
}

/** Builders for the messages this head unit sends. Field numbers match app/src/main/proto/wireless.proto. */
object AaMessages {
    const val SECURITY_WPA2_PERSONAL = 8L
    const val ACCESS_POINT_STATIC = 0L

    fun versionRequest(major: Int = 4, minor: Int = 2): ByteArray =
        MiniProto.Writer().varint(1, major.toLong()).varint(2, minor.toLong()).build()

    fun startRequest(ip: String, port: Int): ByteArray =
        MiniProto.Writer().string(1, ip).varint(2, port.toLong()).varint(3, 0).build()

    fun infoResponse(ssid: String, key: String, bssid: String): ByteArray =
        MiniProto.Writer().string(1, ssid).string(2, key).string(3, bssid)
            .varint(4, SECURITY_WPA2_PERSONAL).varint(5, ACCESS_POINT_STATIC).build()
}

/** Wi-Fi details the harness hands to a phone that asks for them. */
class AaWifiInfo(val ip: String, val port: Int, val ssid: String, val key: String, val bssid: String)

/**
 * A complete head-unit side of the wireless handshake for the Mac harness: version, start request,
 * credentials, then logging whatever the phone reports. The app does not use this; it hands the
 * RFCOMM streams to its own handshake manager, which owns the real credentials.
 */
class AaHandshakeServer(private val ch: BtChannel, private val wifi: AaWifiInfo, private val log: BtLog, private val onStartResponse: (() -> Unit)? = null) {
    private val buf = ByteArrayOutputStream()
    @Volatile var phoneAskedForInfo = false
    @Volatile var reachedStatus: Int? = null

    fun start() {
        ch.onData = { data -> handle(data) }
        log.log("AA: phone opened the Android Auto RFCOMM channel; sending WifiVersionRequest 4.2")
        send(AaType.VERSION_REQUEST, AaMessages.versionRequest())
    }

    private fun send(type: Int, payload: ByteArray) {
        log.log("AA: -> ${AaType.name(type)} ${MiniProto.render(payload)}")
        ch.write(AaFraming.frame(type, payload))
    }

    private fun handle(data: ByteArray) {
        buf.write(data)
        for ((type, payload) in AaFraming.drain(buf)) {
            log.log("AA: <- ${AaType.name(type)} ${MiniProto.render(payload)}")
            when (type) {
                AaType.VERSION_RESPONSE -> send(AaType.START_REQUEST, AaMessages.startRequest(wifi.ip, wifi.port))
                AaType.INFO_REQUEST -> {
                    phoneAskedForInfo = true
                    log.log("AA: phone asked for Wi-Fi credentials; answering ssid=${wifi.ssid}")
                    send(AaType.INFO_RESPONSE, AaMessages.infoResponse(wifi.ssid, wifi.key, wifi.bssid))
                }
                AaType.START_RESPONSE -> onStartResponse?.invoke()
                AaType.PING_REQUEST -> { log.log("AA: -> PingResponse (echo)"); ch.write(AaFraming.frame(AaType.PING_RESPONSE, payload)) }
                AaType.CONNECT_STATUS -> {
                    val st = (MiniProto.parse(payload).firstOrNull { it.number == 1 } as? MiniProto.Field.Varint)?.value?.toInt() ?: 0
                    reachedStatus = st
                    log.log("AA: phone reports Wi-Fi join status $st (${if (st == 0) "joined" else "NOT joined"})")
                }
            }
        }
    }
}
