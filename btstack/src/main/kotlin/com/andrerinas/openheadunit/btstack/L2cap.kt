package com.andrerinas.openheadunit.btstack

/** Users of an L2CAP channel (SDP, RFCOMM). All callbacks run on the stack thread. */
interface L2capUser {
    fun onOpen(ch: L2capChannel)
    fun onData(ch: L2capChannel, data: ByteArray)
    fun onClosed(ch: L2capChannel, reason: String)
}

class L2capChannel(
    val link: L2capLink,
    val localCid: Int,
    var remoteCid: Int,
    val psm: Int,
    var user: L2capUser?,
) {
    var open = false
    var localConfigDone = false   // the peer accepted our configuration
    var remoteConfigDone = false  // we accepted the peer's configuration
    var sentConfigReq = false
    /** Largest SDU the peer accepts from us (its MTU option; 672 until told otherwise). */
    var outMtu = 672
    var closed = false

    fun send(data: ByteArray) {
        if (!closed) link.sendOnChannel(this, data)
    }

    fun close() = link.disconnect(this)
}

/** Opcodes and constants. */
object L2cap {
    const val CID_SIGNALLING = 1
    const val PSM_SDP = 0x0001
    const val PSM_RFCOMM = 0x0003

    const val CMD_REJECT = 1
    const val CONN_REQ = 2
    const val CONN_RSP = 3
    const val CONF_REQ = 4
    const val CONF_RSP = 5
    const val DISC_REQ = 6
    const val DISC_RSP = 7
    const val ECHO_REQ = 8
    const val ECHO_RSP = 9
    const val INFO_REQ = 10
    const val INFO_RSP = 11

    /** One signalling command: [code][id][len16 LE][data]. */
    fun signal(code: Int, id: Int, data: ByteArray): ByteArray =
        Bytes.concat(byteArrayOf(code.toByte(), id.toByte()), Bytes.putLe16(data.size), data)

    class Signal(val code: Int, val id: Int, val data: ByteArray)

    /** A signalling PDU may carry several commands back to back. */
    fun parseSignals(p: ByteArray): List<Signal> {
        val out = ArrayList<Signal>()
        var o = 0
        while (o + 4 <= p.size) {
            val len = Bytes.le16(p, o + 2)
            if (o + 4 + len > p.size) break
            out.add(Signal(Bytes.u8(p, o), Bytes.u8(p, o + 1), p.copyOfRange(o + 4, o + 4 + len)))
            o += 4 + len
        }
        return out
    }

    fun mtuOption(mtu: Int): ByteArray = byteArrayOf(1, 2) + Bytes.putLe16(mtu)

    /** Reads the MTU and the retransmission/flow-control mode from a configuration option block. */
    class ConfOptions(val mtu: Int?, val rfcMode: Int?, val raw: ByteArray)

    fun parseOptions(d: ByteArray, from: Int): ConfOptions {
        var o = from
        var mtu: Int? = null
        var mode: Int? = null
        while (o + 2 <= d.size) {
            val type = Bytes.u8(d, o) and 0x7F
            val len = Bytes.u8(d, o + 1)
            if (o + 2 + len > d.size) break
            when (type) {
                1 -> if (len >= 2) mtu = Bytes.le16(d, o + 2)
                4 -> if (len >= 1) mode = Bytes.u8(d, o + 2)
            }
            o += 2 + len
        }
        return ConfOptions(mtu, mode, d.copyOfRange(minOf(from, d.size), d.size))
    }
}

/** The L2CAP state for one ACL link (one HCI handle). */
class L2capLink(
    val handle: Int,
    val peer: String,
    private val hci: HciCore,
    private val log: BtLog,
) {
    private val servers = HashMap<Int, (L2capChannel) -> L2capUser>()
    private val channels = HashMap<Int, L2capChannel>()   // by local CID
    private var nextCid = 0x0040
    private var nextId = 1
    private val pendingConnect = HashMap<Int, L2capChannel>() // signalling id -> channel
    var inMtu = 1024

    /** [factory] makes the per-channel user when a peer opens [psm]. */
    fun registerServer(psm: Int, factory: (L2capChannel) -> L2capUser) { servers[psm] = factory }

    private fun id(): Int { val r = nextId; nextId = if (nextId >= 255) 1 else nextId + 1; return r }
    private fun signal(code: Int, id: Int, data: ByteArray) = hci.sendL2cap(handle, L2cap.CID_SIGNALLING, L2cap.signal(code, id, data))

    fun sendOnChannel(ch: L2capChannel, data: ByteArray) {
        val max = ch.outMtu
        if (data.size > max) log.log("L2CAP $peer: warning, ${data.size}-byte SDU exceeds peer MTU $max on cid 0x%04x".format(ch.localCid))
        hci.sendL2cap(handle, ch.remoteCid, data)
    }

    fun channelFor(psm: Int): L2capChannel? = channels.values.firstOrNull { it.psm == psm && it.open }

    /** Initiates a channel. [user] is told when it is configured both ways. */
    fun connect(psm: Int, user: L2capUser): L2capChannel {
        val ch = L2capChannel(this, nextCid++, 0, psm, user)
        channels[ch.localCid] = ch
        val i = id()
        pendingConnect[i] = ch
        log.log("L2CAP $peer: connecting PSM 0x%04x (local cid 0x%04x)".format(psm, ch.localCid))
        signal(L2cap.CONN_REQ, i, Bytes.concat(Bytes.putLe16(psm), Bytes.putLe16(ch.localCid)))
        return ch
    }

    fun disconnect(ch: L2capChannel) {
        if (ch.closed) return
        log.log("L2CAP $peer: disconnecting cid 0x%04x/0x%04x".format(ch.localCid, ch.remoteCid))
        signal(L2cap.DISC_REQ, id(), Bytes.concat(Bytes.putLe16(ch.remoteCid), Bytes.putLe16(ch.localCid)))
        closeChannel(ch, "local disconnect")
    }

    fun closeAll(reason: String) {
        for (ch in channels.values.toList()) closeChannel(ch, reason)
    }

    private fun closeChannel(ch: L2capChannel, reason: String) {
        if (ch.closed) return
        ch.closed = true
        ch.open = false
        channels.remove(ch.localCid)
        ch.user?.onClosed(ch, reason)
    }

    fun onPdu(cid: Int, payload: ByteArray) {
        if (cid == L2cap.CID_SIGNALLING) {
            for (s in L2cap.parseSignals(payload)) handleSignal(s)
        } else {
            val ch = channels[cid]
            if (ch == null || !ch.open) {
                log.log("L2CAP $peer: data on unknown/closed cid 0x%04x (${payload.size} bytes) dropped".format(cid))
                return
            }
            ch.user?.onData(ch, payload)
        }
    }

    private fun handleSignal(s: L2cap.Signal) {
        val d = s.data
        when (s.code) {
            L2cap.CONN_REQ -> {
                if (d.size < 4) return
                val psm = Bytes.le16(d, 0)
                val scid = Bytes.le16(d, 2)
                val factory = servers[psm]
                log.log("L2CAP $peer: connection request PSM 0x%04x from cid 0x%04x -> ${if (factory != null) "accepting" else "refusing (no service)"}".format(psm, scid))
                if (factory == null) {
                    signal(L2cap.CONN_RSP, s.id, Bytes.concat(Bytes.putLe16(0), Bytes.putLe16(scid), Bytes.putLe16(2), Bytes.putLe16(0)))
                    return
                }
                val ch = L2capChannel(this, nextCid++, scid, psm, null)
                ch.user = factory(ch)
                channels[ch.localCid] = ch
                signal(L2cap.CONN_RSP, s.id, Bytes.concat(Bytes.putLe16(ch.localCid), Bytes.putLe16(scid), Bytes.putLe16(0), Bytes.putLe16(0)))
                sendConfigReq(ch)
            }
            L2cap.CONN_RSP -> {
                if (d.size < 8) return
                val dcid = Bytes.le16(d, 0)
                val scid = Bytes.le16(d, 2)
                val result = Bytes.le16(d, 4)
                val ch = pendingConnect[s.id] ?: channels[scid] ?: return
                if (result == 1) { log.log("L2CAP $peer: connect pending"); return }
                pendingConnect.remove(s.id)
                if (result != 0) {
                    log.log("L2CAP $peer: PSM 0x%04x refused, result $result".format(ch.psm))
                    closeChannel(ch, "refused $result")
                    return
                }
                ch.remoteCid = dcid
                sendConfigReq(ch)
            }
            L2cap.CONF_REQ -> {
                if (d.size < 4) return
                val dcid = Bytes.le16(d, 0)
                val flags = Bytes.le16(d, 2)
                val ch = channels[dcid]
                if (ch == null) { signal(L2cap.CMD_REJECT, s.id, Bytes.putLe16(2) + Bytes.putLe16(dcid) + Bytes.putLe16(0)); return }
                val opts = L2cap.parseOptions(d, 4)
                if (opts.rfcMode != null && opts.rfcMode != 0) {
                    log.log("L2CAP $peer: peer proposed mode ${opts.rfcMode}; asking for basic mode")
                    // Unacceptable parameters, with the one we can do: RFC option, basic mode.
                    val rfc = byteArrayOf(4, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0)
                    signal(L2cap.CONF_RSP, s.id, Bytes.concat(Bytes.putLe16(ch.remoteCid), Bytes.putLe16(0), Bytes.putLe16(1), rfc.copyOf(11)))
                    return
                }
                if (opts.mtu != null) ch.outMtu = opts.mtu
                // Continuation flag: more options follow in a later request; just acknowledge.
                signal(L2cap.CONF_RSP, s.id, Bytes.concat(Bytes.putLe16(ch.remoteCid), Bytes.putLe16(flags), Bytes.putLe16(0)))
                if (flags and 1 == 0) {
                    ch.remoteConfigDone = true
                    log.log("L2CAP $peer: cid 0x%04x peer MTU ${ch.outMtu}".format(ch.localCid))
                    maybeOpen(ch)
                }
            }
            L2cap.CONF_RSP -> {
                if (d.size < 6) return
                val scid = Bytes.le16(d, 0)
                val result = Bytes.le16(d, 4)
                val ch = channels[scid] ?: return
                if (result != 0) {
                    log.log("L2CAP $peer: our configuration for cid 0x%04x was refused (result $result); closing".format(ch.localCid))
                    disconnect(ch)
                    return
                }
                ch.localConfigDone = true
                maybeOpen(ch)
            }
            L2cap.DISC_REQ -> {
                if (d.size < 4) return
                val dcid = Bytes.le16(d, 0)
                val scid = Bytes.le16(d, 2)
                signal(L2cap.DISC_RSP, s.id, Bytes.concat(Bytes.putLe16(dcid), Bytes.putLe16(scid)))
                val ch = channels[dcid]
                if (ch != null) {
                    log.log("L2CAP $peer: peer closed cid 0x%04x (PSM 0x%04x)".format(ch.localCid, ch.psm))
                    closeChannel(ch, "peer disconnect")
                }
            }
            L2cap.DISC_RSP -> { /* our disconnect was already handled locally */ }
            L2cap.ECHO_REQ -> signal(L2cap.ECHO_RSP, s.id, d)
            L2cap.INFO_REQ -> {
                if (d.size < 2) return
                val type = Bytes.le16(d, 0)
                val body: ByteArray? = when (type) {
                    1 -> Bytes.putLe16(672)                    // connectionless MTU
                    2 -> Bytes.putBe32(0).reversedArray()      // extended features: none (basic mode only)
                    3 -> byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0) // fixed channels: signalling only
                    else -> null
                }
                log.log("L2CAP $peer: information request type $type")
                if (body == null) signal(L2cap.INFO_RSP, s.id, Bytes.concat(Bytes.putLe16(type), Bytes.putLe16(1)))
                else signal(L2cap.INFO_RSP, s.id, Bytes.concat(Bytes.putLe16(type), Bytes.putLe16(0), body))
            }
            L2cap.INFO_RSP, L2cap.CMD_REJECT -> log.log("L2CAP $peer: signalling code ${s.code} ${Bytes.hex(d)}")
            else -> {
                log.log("L2CAP $peer: unknown signalling code ${s.code}, rejecting")
                signal(L2cap.CMD_REJECT, s.id, Bytes.putLe16(0))
            }
        }
    }

    private fun sendConfigReq(ch: L2capChannel) {
        if (ch.sentConfigReq) return
        ch.sentConfigReq = true
        signal(L2cap.CONF_REQ, id(), Bytes.concat(Bytes.putLe16(ch.remoteCid), Bytes.putLe16(0), L2cap.mtuOption(inMtu)))
    }

    private fun maybeOpen(ch: L2capChannel) {
        if (ch.open || ch.closed || !ch.localConfigDone || !ch.remoteConfigDone) return
        ch.open = true
        log.log("L2CAP $peer: channel open PSM 0x%04x cid 0x%04x<->0x%04x".format(ch.psm, ch.localCid, ch.remoteCid))
        ch.user?.onOpen(ch)
    }
}
