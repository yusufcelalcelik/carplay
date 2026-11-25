package com.andrerinas.openheadunit.btstack

import java.io.ByteArrayOutputStream

/** SDP data elements. [Uuid] always holds the full 128 bits, so 16/32/128-bit forms compare equal. */
sealed class De {
    data class UInt(val value: Long, val size: Int) : De()
    data class Text(val value: String) : De()
    data class Uuid(val bytes: ByteArray) : De() {
        override fun equals(other: Any?) = other is Uuid && other.bytes.contentEquals(bytes)
        override fun hashCode() = bytes.contentHashCode()
        override fun toString(): String = Sdp.uuidString(bytes)
    }
    data class Bool(val value: Boolean) : De()
    data class Seq(val items: List<De>) : De()
    data class Alt(val items: List<De>) : De()
    data class Other(val type: Int, val raw: ByteArray) : De()
}

object Sdp {
    const val PSM = 0x0001

    // PDU ids
    const val ERROR_RSP = 0x01
    const val SEARCH_REQ = 0x02
    const val SEARCH_RSP = 0x03
    const val ATTR_REQ = 0x04
    const val ATTR_RSP = 0x05
    const val SEARCH_ATTR_REQ = 0x06
    const val SEARCH_ATTR_RSP = 0x07

    // Attribute ids
    const val ATTR_HANDLE = 0x0000
    const val ATTR_CLASS_IDS = 0x0001
    const val ATTR_STATE = 0x0002
    const val ATTR_ID = 0x0003
    const val ATTR_PROTOCOLS = 0x0004
    const val ATTR_BROWSE = 0x0005
    const val ATTR_LANG_BASE = 0x0006
    const val ATTR_PROFILES = 0x0009
    const val ATTR_NAME = 0x0100
    const val ATTR_HF_FEATURES = 0x0311

    private val BASE = Bytes.fromHex("0000000000001000800000805F9B34FB")

    fun uuid16(v: Int): De.Uuid { val b = BASE.copyOf(); b[2] = (v shr 8).toByte(); b[3] = v.toByte(); return De.Uuid(b) }
    fun uuid128(s: String): De.Uuid = De.Uuid(Bytes.fromHex(s.replace("-", "")))
    fun uuidString(b: ByteArray): String {
        val h = Bytes.hex(b)
        return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
    }

    fun u8(v: Int) = De.UInt(v.toLong(), 1)
    fun u16(v: Int) = De.UInt(v.toLong(), 2)
    fun u32(v: Long) = De.UInt(v, 4)
    fun seq(vararg i: De) = De.Seq(i.toList())

    // ---- encoding ----
    fun encode(e: De): ByteArray {
        val out = ByteArrayOutputStream()
        write(out, e)
        return out.toByteArray()
    }

    private fun header(out: ByteArrayOutputStream, type: Int, len: Int) {
        // Variable-size elements: smallest length field that fits.
        when {
            len <= 0xFF -> { out.write((type shl 3) or 5); out.write(len) }
            len <= 0xFFFF -> { out.write((type shl 3) or 6); out.write(len shr 8); out.write(len and 0xFF) }
            else -> { out.write((type shl 3) or 7); out.write(Bytes.putBe32(len.toLong())) }
        }
    }

    private fun write(out: ByteArrayOutputStream, e: De) {
        when (e) {
            is De.UInt -> {
                val idx = when (e.size) { 1 -> 0; 2 -> 1; 4 -> 2; 8 -> 3; else -> error("uint size") }
                out.write((1 shl 3) or idx)
                for (i in e.size - 1 downTo 0) out.write(((e.value shr (8 * i)) and 0xFF).toInt())
            }
            is De.Uuid -> {
                // Use the short forms where the UUID is on the Bluetooth base.
                if (e.bytes.copyOfRange(4, 16).contentEquals(BASE.copyOfRange(4, 16))) {
                    if (e.bytes[0].toInt() == 0 && e.bytes[1].toInt() == 0) {
                        out.write((3 shl 3) or 1); out.write(e.bytes, 2, 2)
                    } else { out.write((3 shl 3) or 2); out.write(e.bytes, 0, 4) }
                } else { out.write((3 shl 3) or 4); out.write(e.bytes) }
            }
            is De.Text -> { val b = e.value.toByteArray(Charsets.UTF_8); header(out, 4, b.size); out.write(b) }
            is De.Bool -> { out.write((5 shl 3) or 0); out.write(if (e.value) 1 else 0) }
            is De.Seq -> { val body = ByteArrayOutputStream(); e.items.forEach { write(body, it) }; header(out, 6, body.size()); out.write(body.toByteArray()) }
            is De.Alt -> { val body = ByteArrayOutputStream(); e.items.forEach { write(body, it) }; header(out, 7, body.size()); out.write(body.toByteArray()) }
            is De.Other -> out.write(e.raw)
        }
    }

    // ---- decoding ----
    /** Parses one element at [off]; returns it and the offset after it. Throws IllegalArgumentException on bad data. */
    fun decode(b: ByteArray, off: Int): Pair<De, Int> {
        require(off < b.size) { "SDP element out of data" }
        val h = Bytes.u8(b, off)
        val type = h shr 3
        val idx = h and 7
        var p = off + 1
        val len: Int
        when {
            type == 0 -> return Pair(De.Other(0, byteArrayOf(h.toByte())), p)
            idx <= 4 -> len = when (idx) { 0 -> 1; 1 -> 2; 2 -> 4; 3 -> 8; else -> 16 }.let { if (type == 5) 1 else it }
            idx == 5 -> { len = Bytes.u8(b, p); p += 1 }
            idx == 6 -> { len = Bytes.be16(b, p); p += 2 }
            else -> { len = Bytes.be32(b, p).toInt(); p += 4 }
        }
        require(len >= 0 && p + len <= b.size) { "SDP element length $len exceeds data" }
        val end = p + len
        val e: De = when (type) {
            1 -> { var v = 0L; for (i in 0 until len) v = (v shl 8) or Bytes.u8(b, p + i).toLong(); De.UInt(v, len) }
            3 -> when (len) {
                2 -> uuid16(Bytes.be16(b, p))
                4 -> { val u = BASE.copyOf(); System.arraycopy(b, p, u, 0, 4); De.Uuid(u) }
                16 -> De.Uuid(b.copyOfRange(p, end))
                else -> De.Other(type, b.copyOfRange(p, end))
            }
            4, 8 -> De.Text(String(b, p, len, Charsets.UTF_8))
            5 -> De.Bool(b[p].toInt() != 0)
            6, 7 -> {
                val items = ArrayList<De>()
                var q = p
                while (q < end) { val (x, n) = decode(b, q); items.add(x); q = n }
                if (type == 6) De.Seq(items) else De.Alt(items)
            }
            else -> De.Other(type, b.copyOfRange(p, end))
        }
        return Pair(e, end)
    }

    fun uuidsIn(e: De, into: MutableSet<De.Uuid> = HashSet()): Set<De.Uuid> {
        when (e) {
            is De.Uuid -> into.add(e)
            is De.Seq -> e.items.forEach { uuidsIn(it, into) }
            is De.Alt -> e.items.forEach { uuidsIn(it, into) }
            else -> {}
        }
        return into
    }

    /** The RFCOMM server channels named in a ProtocolDescriptorList attribute value. */
    fun rfcommChannels(protocolList: De): List<Int> {
        val out = ArrayList<Int>()
        val rfcomm = uuid16(0x0003)
        if (protocolList is De.Seq) for (proto in protocolList.items) {
            if (proto is De.Seq && proto.items.isNotEmpty() && proto.items[0] == rfcomm && proto.items.size > 1) {
                val ch = proto.items[1]
                if (ch is De.UInt) out.add(ch.value.toInt())
            }
        }
        return out
    }

    /** Pretty-prints an element for logs. */
    fun show(e: De): String = when (e) {
        is De.UInt -> "0x%x".format(e.value)
        is De.Text -> "\"${e.value}\""
        is De.Uuid -> e.toString()
        is De.Bool -> e.value.toString()
        is De.Seq -> e.items.joinToString(", ", "[", "]") { show(it) }
        is De.Alt -> e.items.joinToString(", ", "alt[", "]") { show(it) }
        is De.Other -> "other(${e.type})"
    }
}

class SdpRecord(val handle: Long, val name: String, attrs: Map<Int, De>) {
    val attributes: Map<Int, De> = java.util.TreeMap(attrs)
    val uuids: Set<De.Uuid> by lazy { val s = HashSet<De.Uuid>(); attributes.values.forEach { Sdp.uuidsIn(it, s) }; s }
}

object SdpRecords {
    val AA_UUID = Sdp.uuid128("4de17a00-52cb-11e6-bdf4-0800200c9a66")
    val HFP_HF = 0x111E
    val HFP_AG = 0x111F
    val HSP_AG = 0x1112
    val GENERIC_AUDIO = 0x1203

    private val PUBLIC_BROWSE = Sdp.uuid16(0x1002)

    private fun protocols(rfcommChannel: Int) = Sdp.seq(
        Sdp.seq(Sdp.uuid16(0x0100)),
        Sdp.seq(Sdp.uuid16(0x0003), Sdp.u8(rfcommChannel))
    )

    private val langBase = Sdp.seq(Sdp.u16(0x656E), Sdp.u16(0x006A), Sdp.u16(0x0100))

    /** Android Auto wireless: one class UUID, L2CAP + RFCOMM on [channel]. */
    fun androidAutoWireless(handle: Long, channel: Int, name: String = "Android Auto Wireless") = SdpRecord(
        handle, name, mapOf(
            Sdp.ATTR_HANDLE to Sdp.u32(handle),
            Sdp.ATTR_CLASS_IDS to Sdp.seq(AA_UUID),
            Sdp.ATTR_PROTOCOLS to protocols(channel),
            Sdp.ATTR_BROWSE to Sdp.seq(PUBLIC_BROWSE),
            Sdp.ATTR_LANG_BASE to langBase,
            Sdp.ATTR_NAME to De.Text(name),
        )
    )

    /** Serial Port Profile, for the Bluetooth debug console. */
    fun serialPort(handle: Long, channel: Int, name: String = "Fiorino Debug") = SdpRecord(
        handle, name, mapOf(
            Sdp.ATTR_HANDLE to Sdp.u32(handle),
            Sdp.ATTR_CLASS_IDS to Sdp.seq(Sdp.uuid16(0x1101)),
            Sdp.ATTR_PROTOCOLS to protocols(channel),
            Sdp.ATTR_BROWSE to Sdp.seq(PUBLIC_BROWSE),
            Sdp.ATTR_LANG_BASE to langBase,
            Sdp.ATTR_PROFILES to Sdp.seq(Sdp.seq(Sdp.uuid16(0x1101), Sdp.u16(0x0102))),
            Sdp.ATTR_NAME to De.Text(name),
        )
    )

    /** Hands-Free unit (the head-unit side of HFP 1.7) with no optional features. */
    fun handsFree(handle: Long, channel: Int, name: String = "Hands-Free") = SdpRecord(
        handle, name, mapOf(
            Sdp.ATTR_HANDLE to Sdp.u32(handle),
            Sdp.ATTR_CLASS_IDS to Sdp.seq(Sdp.uuid16(HFP_HF), Sdp.uuid16(GENERIC_AUDIO)),
            Sdp.ATTR_PROTOCOLS to protocols(channel),
            Sdp.ATTR_BROWSE to Sdp.seq(PUBLIC_BROWSE),
            Sdp.ATTR_LANG_BASE to langBase,
            Sdp.ATTR_PROFILES to Sdp.seq(Sdp.seq(Sdp.uuid16(HFP_HF), Sdp.u16(0x0107))),
            Sdp.ATTR_NAME to De.Text(name),
            Sdp.ATTR_HF_FEATURES to Sdp.u16(0),
        )
    )
}

/** SDP server: answers the three search PDUs, with continuation. One instance per ACL link channel. */
class SdpServer(private val records: () -> List<SdpRecord>, private val log: BtLog, private val peer: String) : L2capUser {

    override fun onOpen(ch: L2capChannel) {}
    override fun onClosed(ch: L2capChannel, reason: String) { log.log("SDP $peer: channel closed ($reason)") }

    override fun onData(ch: L2capChannel, data: ByteArray) {
        if (data.size < 5) return
        val pdu = Bytes.u8(data, 0)
        val tid = Bytes.be16(data, 1)
        val plen = Bytes.be16(data, 3)
        val p = data.copyOfRange(5, minOf(data.size, 5 + plen))
        try {
            when (pdu) {
                Sdp.SEARCH_REQ -> serviceSearch(ch, tid, p)
                Sdp.ATTR_REQ -> serviceAttribute(ch, tid, p)
                Sdp.SEARCH_ATTR_REQ -> serviceSearchAttribute(ch, tid, p)
                else -> { log.log("SDP $peer: unsupported PDU 0x%02x".format(pdu)); error(ch, tid, 0x0003) }
            }
        } catch (e: IllegalArgumentException) {
            log.log("SDP $peer: bad request (${e.message})")
            error(ch, tid, 0x0003)
        } catch (e: IndexOutOfBoundsException) {
            log.log("SDP $peer: truncated request")
            error(ch, tid, 0x0003)
        }
    }

    private fun send(ch: L2capChannel, pdu: Int, tid: Int, params: ByteArray) =
        ch.send(Bytes.concat(byteArrayOf(pdu.toByte()), Bytes.putBe16(tid), Bytes.putBe16(params.size), params))

    private fun error(ch: L2capChannel, tid: Int, code: Int) = send(ch, Sdp.ERROR_RSP, tid, Bytes.putBe16(code))

    private fun matching(pattern: De): List<SdpRecord> {
        require(pattern is De.Seq) { "pattern not a sequence" }
        val wanted = pattern.items.map { it as? De.Uuid ?: throw IllegalArgumentException("pattern item") }
        return records().filter { r -> wanted.all { it in r.uuids } }
    }

    private fun serviceSearch(ch: L2capChannel, tid: Int, p: ByteArray) {
        val (pattern, o) = Sdp.decode(p, 0)
        val max = Bytes.be16(p, o)
        val hits = matching(pattern).take(max)
        log.log("SDP $peer: ServiceSearch ${Sdp.show(pattern)} -> ${hits.size} record(s): ${hits.joinToString { it.name }}")
        val body = ByteArrayOutputStream()
        hits.forEach { body.write(Bytes.putBe32(it.handle)) }
        send(ch, Sdp.SEARCH_RSP, tid, Bytes.concat(Bytes.putBe16(hits.size), Bytes.putBe16(hits.size), body.toByteArray(), byteArrayOf(0)))
    }

    private fun attrIds(list: De): List<Pair<Int, Int>> {
        require(list is De.Seq) { "attribute list not a sequence" }
        return list.items.map {
            val u = it as? De.UInt ?: throw IllegalArgumentException("attribute id")
            if (u.size == 2) Pair(u.value.toInt(), u.value.toInt())
            else Pair(((u.value shr 16) and 0xFFFF).toInt(), (u.value and 0xFFFF).toInt())
        }
    }

    private fun attributeListFor(r: SdpRecord, ranges: List<Pair<Int, Int>>): De.Seq {
        val items = ArrayList<De>()
        for ((id, v) in r.attributes) {
            if (ranges.any { id >= it.first && id <= it.second }) { items.add(Sdp.u16(id)); items.add(v) }
        }
        return De.Seq(items)
    }

    private fun serviceAttribute(ch: L2capChannel, tid: Int, p: ByteArray) {
        val handle = Bytes.be32(p, 0)
        val maxBytes = Bytes.be16(p, 4)
        val (ids, o) = Sdp.decode(p, 6)
        val r = records().firstOrNull { it.handle == handle }
        if (r == null) { log.log("SDP $peer: ServiceAttribute for unknown handle $handle"); return error(ch, tid, 0x0002) }
        log.log("SDP $peer: ServiceAttribute ${r.name} ${Sdp.show(ids)}")
        respondChunked(ch, tid, p, o, maxBytes, Sdp.ATTR_RSP, Sdp.encode(attributeListFor(r, attrIds(ids))))
    }

    private fun serviceSearchAttribute(ch: L2capChannel, tid: Int, p: ByteArray) {
        val (pattern, o1) = Sdp.decode(p, 0)
        val maxBytes = Bytes.be16(p, o1)
        val (ids, o2) = Sdp.decode(p, o1 + 2)
        val ranges = attrIds(ids)
        val hits = matching(pattern)
        log.log("SDP $peer: ServiceSearchAttribute ${Sdp.show(pattern)} attrs ${Sdp.show(ids)} -> ${hits.size} record(s): ${hits.joinToString { it.name }}")
        val all = De.Seq(hits.map { attributeListFor(it, ranges) })
        respondChunked(ch, tid, p, o2, maxBytes, Sdp.SEARCH_ATTR_RSP, Sdp.encode(all))
    }

    /** Slices [full] into responses no larger than the requester's byte count and our peer's MTU, using a 2-byte offset as continuation state. */
    private fun respondChunked(ch: L2capChannel, tid: Int, req: ByteArray, contOff: Int, maxBytes: Int, rspPdu: Int, full: ByteArray) {
        var offset = 0
        val contLen = Bytes.u8(req, contOff)
        if (contLen != 0) {
            if (contLen != 2) { error(ch, tid, 0x0005); return }
            offset = Bytes.be16(req, contOff + 1)
            if (offset > full.size) { error(ch, tid, 0x0005); return }
        }
        val room = ch.outMtu - 5 - 2 - 3
        val chunk = minOf(full.size - offset, minOf(maxBytes, room))
        val cont = if (offset + chunk < full.size) Bytes.concat(byteArrayOf(2), Bytes.putBe16(offset + chunk)) else byteArrayOf(0)
        send(ch, rspPdu, tid, Bytes.concat(Bytes.putBe16(chunk), full.copyOfRange(offset, offset + chunk), cont))
    }
}

/**
 * SDP client for one question: which RFCOMM channels does a remote device offer for a UUID? Handles
 * continuation. Used to find the phone's hands-free audio gateway.
 */
class SdpRfcommQuery(
    private val uuid: De.Uuid,
    private val log: BtLog,
    private val peer: String,
    private val done: (List<Int>?) -> Unit,
) : L2capUser {
    private var tid = 1
    private val acc = ByteArrayOutputStream()
    private var finished = false
    private var lastCont: ByteArray = byteArrayOf(0)

    override fun onOpen(ch: L2capChannel) = request(ch)

    private fun request(ch: L2capChannel) {
        val params = Bytes.concat(
            Sdp.encode(Sdp.seq(uuid)),
            Bytes.putBe16(0x0400),
            Sdp.encode(Sdp.seq(Sdp.u16(Sdp.ATTR_PROTOCOLS))),
            lastCont
        )
        ch.send(Bytes.concat(byteArrayOf(Sdp.SEARCH_ATTR_REQ.toByte()), Bytes.putBe16(tid++), Bytes.putBe16(params.size), params))
    }

    override fun onData(ch: L2capChannel, data: ByteArray) {
        if (finished) return
        try {
            val pdu = Bytes.u8(data, 0)
            if (pdu != Sdp.SEARCH_ATTR_RSP) { log.log("SDP $peer: query answered PDU 0x%02x".format(pdu)); finish(ch, null); return }
            val count = Bytes.be16(data, 5)
            acc.write(data, 7, count)
            val contLen = Bytes.u8(data, 7 + count)
            if (contLen != 0) {
                lastCont = data.copyOfRange(7 + count, 7 + count + 1 + contLen)
                request(ch)
                return
            }
            val (top, _) = Sdp.decode(acc.toByteArray(), 0)
            val channels = ArrayList<Int>()
            if (top is De.Seq) for (rec in top.items) if (rec is De.Seq) {
                var i = 0
                while (i + 1 < rec.items.size) {
                    val id = rec.items[i] as? De.UInt
                    if (id != null && id.value.toInt() == Sdp.ATTR_PROTOCOLS) channels.addAll(Sdp.rfcommChannels(rec.items[i + 1]))
                    i += 2
                }
            }
            log.log("SDP $peer: $uuid is on RFCOMM channel(s) $channels")
            finish(ch, channels)
        } catch (e: Exception) {
            log.log("SDP $peer: could not read answer (${e.message})")
            finish(ch, null)
        }
    }

    override fun onClosed(ch: L2capChannel, reason: String) { if (!finished) { finished = true; done(null) } }

    private fun finish(ch: L2capChannel, result: List<Int>?) {
        finished = true
        done(result)
        ch.close()
    }
}
