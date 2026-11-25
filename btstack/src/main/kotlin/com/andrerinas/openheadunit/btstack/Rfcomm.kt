package com.andrerinas.openheadunit.btstack

import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** RFCOMM (ETSI TS 07.10 subset) frame codec. */
object RfcommFrames {
    const val SABM = 0x2F
    const val UA = 0x63
    const val DM = 0x0F
    const val DISC = 0x43
    const val UIH = 0xEF
    const val PF = 0x10

    private val CRC = IntArray(256).also { t ->
        for (i in 0 until 256) {
            var c = i
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xE0 else c ushr 1 }
            t[i] = c
        }
    }

    /** FCS over [len] bytes of [b] from [off]. */
    fun fcs(b: ByteArray, off: Int, len: Int): Int {
        var f = 0xFF
        for (i in off until off + len) f = CRC[f xor (b[i].toInt() and 0xFF)]
        return 0xFF - f
    }

    fun fcsOk(b: ByteArray, off: Int, len: Int, received: Int): Boolean {
        var f = 0xFF
        for (i in off until off + len) f = CRC[f xor (b[i].toInt() and 0xFF)]
        f = CRC[f xor received]
        return f == 0xCF
    }

    class Frame(val dlci: Int, val cr: Int, val control: Int, val pf: Boolean, val credits: Int?, val data: ByteArray)

    /** [control] is the frame type without the P/F bit. For UIH, FCS covers address and control only. */
    fun encode(dlci: Int, cr: Int, control: Int, pf: Boolean, data: ByteArray = Bytes.EMPTY, credits: Int? = null): ByteArray {
        val addr = 1 or (cr shl 1) or (dlci shl 2)
        val ctl = control or (if (pf) PF else 0)
        // The length indicator counts only the information field; the credit octet of a UIH with P/F
        // follows the length field and is not part of it (TS 07.10 / RFCOMM 6.5.2).
        val lenField = if (data.size <= 127) byteArrayOf(((data.size shl 1) or 1).toByte())
        else byteArrayOf(((data.size and 0x7F) shl 1).toByte(), (data.size shr 7).toByte())
        val head = Bytes.concat(byteArrayOf(addr.toByte(), ctl.toByte()), lenField)
        val fcsLen = if (control == UIH) 2 else head.size
        val f = fcs(head, 0, fcsLen)
        val creditOctet = if (credits != null) byteArrayOf(credits.toByte()) else Bytes.EMPTY
        return Bytes.concat(head, creditOctet, data, byteArrayOf(f.toByte()))
    }

    /** Returns null for a malformed frame or bad FCS. [creditBased] says whether a UIH with P/F carries a credit byte. */
    fun decode(b: ByteArray, creditBasedFor: (Int) -> Boolean): Frame? {
        if (b.size < 4) return null
        val addr = Bytes.u8(b, 0)
        val ctl = Bytes.u8(b, 1)
        var o = 2
        var len = Bytes.u8(b, o) shr 1
        val lenBytes: Int
        if (Bytes.u8(b, o) and 1 == 0) {
            if (b.size < 5) return null
            len = len or (Bytes.u8(b, o + 1) shl 7); lenBytes = 2
        } else lenBytes = 1
        o += lenBytes
        val control = ctl and PF.inv()
        val dlci = addr shr 2
        val pf = ctl and PF != 0
        var credits: Int? = null
        if (control == UIH && pf && dlci != 0 && creditBasedFor(dlci)) {
            // The credit octet sits between the length field and the data, outside the length.
            if (b.size < o + 1) return null
            credits = Bytes.u8(b, o)
            o += 1
        }
        if (b.size < o + len + 1) return null
        val fcsLen = if (control == UIH) 2 else 2 + lenBytes
        if (!fcsOk(b, 0, fcsLen, Bytes.u8(b, o + len))) return null
        val data = b.copyOfRange(o, o + len)
        return Frame(dlci, (addr shr 1) and 1, control, pf, credits, data)
    }
}

/** One RFCOMM data link connection, exposed as a pair of byte streams. All stack-side calls run on the stack thread. */
class RfcommChannel(
    val mux: RfcommMux,
    val dlci: Int,
) : BtChannel {
    override val serverChannel: Int get() = dlci shr 1
    override val peer: String get() = mux.peer

    internal var opened = false
    internal var creditBased = false
    internal var txCredits = 0
    internal var rxGranted = 0       // credits we gave the peer that it has not used yet
    internal var maxFrame = 600
    internal var peerMsc = false
    internal var closedFlag = false
    internal val txQueue = ArrayDeque<ByteArray>()

    private val rx = LinkedBlockingQueue<ByteArray>()
    private val EOF = ByteArray(0)

    @Volatile override var closed = false
        private set

    /** Called on the stack thread when bytes arrive; also feeds the blocking [input]. */
    override var onData: ((ByteArray) -> Unit)? = null
    override var onClose: (() -> Unit)? = null
    /** The stack's own close hook (the app owns [onClose]); runs on the stack thread. */
    internal var onClosedInternal: (() -> Unit)? = null

    internal fun deliver(data: ByteArray) {
        rx.add(data)
        onData?.invoke(data)
    }

    internal fun markClosed() {
        if (closed) return
        closed = true
        rx.add(EOF)
        onClosedInternal?.invoke()
        onClose?.invoke()
    }

    /** Queues [data] for sending (thread safe). */
    override fun write(data: ByteArray) { mux.post { mux.enqueue(this, data) } }

    override fun close() { mux.post { mux.closeDlc(this) } }

    override val input: InputStream = object : InputStream() {
        private var cur: ByteArray? = null
        private var pos = 0
        private var eof = false
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (eof) return -1
            if (cur == null || pos >= cur!!.size) {
                // timeoutMs <= 0 blocks until data or close, like a Bluetooth socket.
                val next = if (timeoutMs <= 0) rx.take() else rx.poll(timeoutMs, TimeUnit.MILLISECONDS)
                if (next == null) throw java.net.SocketTimeoutException("rfcomm read timeout")
                if (next === EOF || (next.isEmpty() && closed)) { eof = true; return -1 }
                cur = next; pos = 0
            }
            val n = minOf(len, cur!!.size - pos)
            System.arraycopy(cur!!, pos, b, off, n)
            pos += n
            return n
        }
        override fun available(): Int = (cur?.let { it.size - pos } ?: 0)
    }

    @Volatile override var timeoutMs: Long = 60_000

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = this@RfcommChannel.write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) = this@RfcommChannel.write(b.copyOfRange(off, off + len))
    }
}

interface RfcommServer { fun onChannel(ch: RfcommChannel) }

/** The RFCOMM multiplexer on one L2CAP channel (PSM 3) to one peer. */
class RfcommMux(
    val peer: String,
    private val l2cap: L2capChannel,
    private val exec: StackExecutor,
    private val services: Map<Int, RfcommServer>,
    private val log: BtLog,
) : L2capUser {
    companion object {
        const val INITIAL_CREDITS = 16
        const val CREDIT_REFILL_BELOW = 8
        /** The PN 'k' field is 3 bits: at most 7 initial credits; the rest is granted right after the DLC opens. */
        const val PN_MAX_CREDITS = 7
        const val MAX_FRAME = 600
    }

    var initiator = false
    private val frameLimiter = LogLimiter(20)
    private var muxUp = false
    private val dlcs = HashMap<Int, RfcommChannel>()
    private val creditPlanned = HashSet<Int>() // dlcis whose PN negotiated credit-based flow
    private val pendingOpen = HashMap<Int, (RfcommChannel?) -> Unit>()
    private var onMuxReady: (() -> Unit)? = null
    var onGone: (() -> Unit)? = null

    fun post(r: () -> Unit) = exec.post(r)

    override fun onOpen(ch: L2capChannel) {
        if (initiator) {
            log.log("RFCOMM $peer: starting multiplexer")
            sendFrame(0, RfcommFrames.SABM, true)
        }
    }

    override fun onClosed(ch: L2capChannel, reason: String) {
        log.log("RFCOMM $peer: L2CAP closed ($reason)")
        shutdown()
    }

    private fun shutdown() {
        for (d in dlcs.values.toList()) d.markClosed()
        dlcs.clear()
        for (cb in pendingOpen.values.toList()) cb(null)
        pendingOpen.clear()
        onGone?.invoke()
    }

    /** As initiator: opens server channel [channel] on the peer once the mux is up. */
    fun openChannel(channel: Int, cb: (RfcommChannel?) -> Unit) {
        val dlci = (channel shl 1) or (if (initiator) 0 else 1)
        val go = {
            pendingOpen[dlci] = cb
            val ch = RfcommChannel(this, dlci)
            dlcs[dlci] = ch
            ch.creditBased = true
            creditPlanned.add(dlci)
            log.log("RFCOMM $peer: negotiating DLCI $dlci (channel $channel)")
            sendPn(dlci, true)
        }
        if (muxUp) go() else onMuxReady = go
    }

    private fun crForCommand() = if (initiator) 1 else 0
    private fun crForResponse() = if (initiator) 0 else 1

    private fun sendFrame(dlci: Int, control: Int, command: Boolean, pf: Boolean = true) =
        l2cap.send(RfcommFrames.encode(dlci, if (command) crForCommand() else crForResponse(), control, pf))

    private fun sendUih(dlci: Int, data: ByteArray, credits: Int? = null) {
        val frame = RfcommFrames.encode(dlci, crForCommand(), RfcommFrames.UIH, credits != null, data, credits)
        if (BtDebug.frameLog) frameLimiter.log(log) { "RFCOMM $peer: TX DLCI $dlci ${data.size}B credits=${credits ?: "-"} txCredits=${dlcs[dlci]?.txCredits} frame=${Bytes.hex(frame.copyOf(minOf(frame.size, 40)))}" }
        l2cap.send(frame)
    }

    private fun mcc(type: Int, cmd: Boolean, body: ByteArray): ByteArray =
        Bytes.concat(byteArrayOf(((type shl 2) or (if (cmd) 2 else 0) or 1).toByte(), ((body.size shl 1) or 1).toByte()), body)

    private fun sendPn(dlci: Int, cmd: Boolean, credits: Int = INITIAL_CREDITS, mtu: Int = MAX_FRAME, clByte: Int = if (cmd) 0xF0 else 0xE0) {
        val body = Bytes.concat(
            byteArrayOf(dlci.toByte(), clByte.toByte(), 0, 0), Bytes.putLe16(mtu), byteArrayOf(0, minOf(credits, PN_MAX_CREDITS).toByte())
        )
        sendUih(0, mcc(0x20, cmd, body))
    }

    /** Give the peer the credits the 3-bit PN field could not carry, so it can answer at once. */
    private fun topUpCredits(ch: RfcommChannel) {
        if (!ch.creditBased) return
        val grant = INITIAL_CREDITS - ch.rxGranted
        if (grant <= 0) return
        ch.rxGranted += grant
        log.log("RFCOMM $peer: granting $grant credits on DLCI ${ch.dlci} (peer now has ${ch.rxGranted})")
        sendUih(ch.dlci, Bytes.EMPTY, grant)
    }

    private fun sendMsc(dlci: Int, cmd: Boolean) {
        // Address octet (EA, C/R, DLCI) then V.24 signals: RTC and RTR set, FC clear.
        val body = byteArrayOf(((dlci shl 2) or 3).toByte(), 0x8D.toByte())
        sendUih(0, mcc(0x38, cmd, body))
    }

    override fun onData(ch: L2capChannel, data: ByteArray) {
        if (BtDebug.frameLog) frameLimiter.log(log) { "RFCOMM $peer: L2CAP in ${data.size}B ${Bytes.hex(data.copyOf(minOf(data.size, 32)))}" }
        val f = RfcommFrames.decode(data) { it in creditPlanned } ?: run {
            log.log("RFCOMM $peer: dropped malformed frame ${Bytes.hex(data)}"); return
        }
        when (f.control) {
            RfcommFrames.SABM -> onSabm(f)
            RfcommFrames.UA -> onUa(f)
            RfcommFrames.DM -> onDm(f)
            RfcommFrames.DISC -> onDisc(f)
            RfcommFrames.UIH -> if (f.dlci == 0) onMcc(f.data) else onData(f)
            else -> log.log("RFCOMM $peer: unknown control 0x%02x".format(f.control))
        }
    }

    private fun onSabm(f: RfcommFrames.Frame) {
        if (f.dlci == 0) {
            log.log("RFCOMM $peer: peer opened multiplexer")
            muxUp = true
            initiator = false
            sendFrame(0, RfcommFrames.UA, false)
            return
        }
        val serverCh = f.dlci shr 1
        val svc = services[serverCh]
        if (svc == null) {
            log.log("RFCOMM $peer: SABM for DLCI ${f.dlci} (channel $serverCh) refused, nothing listens there")
            sendFrame(f.dlci, RfcommFrames.DM, false)
            return
        }
        val ch = dlcs.getOrPut(f.dlci) { RfcommChannel(this, f.dlci) }
        ch.creditBased = f.dlci in creditPlanned
        if (ch.creditBased && ch.rxGranted <= 0) { ch.rxGranted = PN_MAX_CREDITS }
        ch.opened = true
        log.log("RFCOMM $peer: channel $serverCh open (DLCI ${f.dlci}, credit flow ${ch.creditBased})")
        sendFrame(f.dlci, RfcommFrames.UA, false)
        sendMsc(f.dlci, true)
        topUpCredits(ch)
        svc.onChannel(ch)
        flush(ch)
    }

    private fun onUa(f: RfcommFrames.Frame) {
        if (f.dlci == 0) {
            if (!muxUp) {
                muxUp = true
                log.log("RFCOMM $peer: multiplexer up")
                onMuxReady?.invoke(); onMuxReady = null
            } else {
                // UA to our DISC on DLCI 0
                shutdown()
            }
            return
        }
        val ch = dlcs[f.dlci] ?: return
        if (!ch.opened) {
            ch.opened = true
            log.log("RFCOMM $peer: DLCI ${f.dlci} established")
            sendMsc(f.dlci, true)
            topUpCredits(ch)
            pendingOpen.remove(f.dlci)?.invoke(ch)
            flush(ch)
        } else {
            // UA to our DISC
            dlcs.remove(f.dlci); ch.markClosed()
        }
    }

    private fun onDm(f: RfcommFrames.Frame) {
        log.log("RFCOMM $peer: DM on DLCI ${f.dlci} (refused or closed)")
        if (f.dlci == 0) { shutdown(); return }
        val ch = dlcs.remove(f.dlci)
        pendingOpen.remove(f.dlci)?.invoke(null)
        ch?.markClosed()
    }

    private fun onDisc(f: RfcommFrames.Frame) {
        sendFrame(f.dlci, RfcommFrames.UA, false)
        if (f.dlci == 0) { log.log("RFCOMM $peer: peer closed multiplexer"); shutdown(); return }
        log.log("RFCOMM $peer: peer closed DLCI ${f.dlci}")
        dlcs.remove(f.dlci)?.markClosed()
    }

    private fun onMcc(b: ByteArray) {
        var o = 0
        while (o + 2 <= b.size) {
            val typeByte = Bytes.u8(b, o)
            val type = typeByte shr 2
            val cmd = typeByte and 2 != 0
            var len = Bytes.u8(b, o + 1) shr 1
            var hdr = 2
            if (Bytes.u8(b, o + 1) and 1 == 0) { len = len or (Bytes.u8(b, o + 2) shl 7); hdr = 3 }
            if (o + hdr + len > b.size) return
            val body = b.copyOfRange(o + hdr, o + hdr + len)
            o += hdr + len
            when (type) {
                0x20 -> onPn(cmd, body)
                0x38 -> onMsc(cmd, body)
                0x08 -> if (cmd) sendUih(0, mcc(0x08, false, body))        // Test
                0x28 -> if (cmd) sendUih(0, mcc(0x28, false, body))        // FCon
                0x18 -> if (cmd) sendUih(0, mcc(0x18, false, body))        // FCoff
                0x30 -> { log.log("RFCOMM $peer: peer sent CLD"); }
                else -> {
                    log.log("RFCOMM $peer: unsupported MCC type 0x%02x, answering NSC".format(type))
                    if (cmd) sendUih(0, mcc(0x04, false, byteArrayOf(typeByte.toByte())))
                }
            }
        }
    }

    private fun onPn(cmd: Boolean, b: ByteArray) {
        if (b.size < 8) return
        val dlci = Bytes.u8(b, 0) and 0x3F
        val cl = Bytes.u8(b, 1) shr 4
        val mtu = Bytes.le16(b, 4)
        val credits = Bytes.u8(b, 7) and 0x07
        val ch = dlcs.getOrPut(dlci) { RfcommChannel(this, dlci) }
        ch.maxFrame = minOf(mtu, l2cap.outMtu - 8, 1000).coerceAtLeast(23)
        if (cmd) {
            // Peer proposes; we answer with credit-based flow if it asked for it.
            val credit = cl == 0xF
            if (credit) { creditPlanned.add(dlci); ch.creditBased = true; ch.txCredits = credits; ch.rxGranted = PN_MAX_CREDITS }
            log.log("RFCOMM $peer: PN command DLCI $dlci mtu $mtu credit-flow $credit credits $credits")
            sendPn(dlci, false, INITIAL_CREDITS, minOf(mtu, MAX_FRAME), if (credit) 0xE0 else 0x00)
        } else {
            val credit = cl == 0xE
            ch.creditBased = credit
            if (credit) { ch.txCredits = credits; ch.rxGranted = PN_MAX_CREDITS } else creditPlanned.remove(dlci)
            log.log("RFCOMM $peer: PN response DLCI $dlci mtu ${ch.maxFrame} credit-flow $credit credits $credits")
            sendFrame(dlci, RfcommFrames.SABM, true)
        }
    }

    private fun onMsc(cmd: Boolean, b: ByteArray) {
        if (b.size < 2) return
        val dlci = Bytes.u8(b, 0) shr 2
        val signals = Bytes.u8(b, 1)
        val fc = signals and 2 != 0
        if (cmd) sendUih(0, mcc(0x38, false, b.copyOf(2)))
        val ch = dlcs[dlci]
        if (ch != null) {
            ch.peerMsc = true
            log.log("RFCOMM $peer: MSC DLCI $dlci signals 0x%02x${if (fc) " (flow stopped)" else ""}".format(signals))
        }
    }

    private fun onData(f: RfcommFrames.Frame) {
        if (BtDebug.frameLog) frameLimiter.log(log) { "RFCOMM $peer: RX DLCI ${f.dlci} ${f.data.size}B credits=${f.credits ?: "-"} data=${Bytes.hex(f.data.copyOf(minOf(f.data.size, 32)))}" }
        val ch = dlcs[f.dlci]
        if (ch == null || !ch.opened) { sendFrame(f.dlci, RfcommFrames.DM, false); return }
        if (f.credits != null) { ch.txCredits += f.credits; flush(ch) }
        if (f.data.isNotEmpty()) {
            if (ch.creditBased) {
                ch.rxGranted -= 1
                if (ch.rxGranted <= CREDIT_REFILL_BELOW) {
                    val grant = INITIAL_CREDITS - ch.rxGranted
                    ch.rxGranted += grant
                    sendUih(ch.dlci, Bytes.EMPTY, grant)
                }
            }
            ch.deliver(f.data)
        }
    }

    fun enqueue(ch: RfcommChannel, data: ByteArray) {
        if (ch.closed) return
        var o = 0
        while (o < data.size) {
            val n = minOf(ch.maxFrame, data.size - o)
            ch.txQueue.add(data.copyOfRange(o, o + n))
            o += n
        }
        flush(ch)
    }

    private fun flush(ch: RfcommChannel) {
        if (!ch.opened) return
        while (ch.txQueue.isNotEmpty() && (!ch.creditBased || ch.txCredits > 0)) {
            val chunk = ch.txQueue.poll()
            if (ch.creditBased) ch.txCredits--
            sendUih(ch.dlci, chunk)
        }
    }

    fun closeDlc(ch: RfcommChannel) {
        if (ch.closed) return
        log.log("RFCOMM $peer: closing DLCI ${ch.dlci}")
        sendFrame(ch.dlci, RfcommFrames.DISC, true)
        // The UA ends it; if none comes, drop it ourselves soon.
        exec.postDelayed(2000) { if (dlcs.remove(ch.dlci) != null) ch.markClosed() }
    }

    fun closeMux() {
        sendFrame(0, RfcommFrames.DISC, true)
    }
}
