package com.andrerinas.openheadunit.btstack

import java.util.ArrayDeque

/**
 * The raw pipe to a Bluetooth controller. Command packets are `[opcode lo, opcode hi, paramLen, params]`,
 * event packets `[eventCode, paramLen, params]`, ACL packets `[handle+flags lo, hi, len lo, hi, data]`:
 * the HCI packets without the H4 type byte. Implementations: Android USB, TCP bridge to libusb on a Mac.
 */
interface HciTransport {
    interface Listener {
        fun onEvent(packet: ByteArray)
        fun onAcl(packet: ByteArray)
        fun onClosed(reason: String)
    }

    fun start(listener: Listener)
    fun sendCommand(packet: ByteArray)
    fun sendAcl(packet: ByteArray)
    fun close()
}

/** Persistent link keys, injected so the core stays free of Android. */
interface LinkKeyStore {
    fun get(addr: String): ByteArray?
    fun put(addr: String, key: ByteArray, keyType: Int)
    /** The most recently bonded phone, the one to wake after a restart. */
    fun lastPeer(): String?
    /** Marks [addr] as the phone to dial: set only once a peer proves it is one (opens hands-free or Android Auto). */
    fun setLastPeer(addr: String) {}
}

class MemoryLinkKeyStore : LinkKeyStore {
    private val keys = LinkedHashMap<String, ByteArray>()
    override fun get(addr: String): ByteArray? = keys[addr]
    private var last: String? = null
    override fun put(addr: String, key: ByteArray, keyType: Int) { keys[addr] = key }
    override fun lastPeer(): String? = last
    override fun setLastPeer(addr: String) { last = addr }
}

object Hci {
    fun opcode(ogf: Int, ocf: Int) = (ogf shl 10) or ocf

    // Link control (OGF 1)
    val INQUIRY = opcode(1, 0x01)
    val CREATE_CONNECTION = opcode(1, 0x05)
    val DISCONNECT = opcode(1, 0x06)
    val ACCEPT_CONNECTION = opcode(1, 0x09)
    val REJECT_CONNECTION = opcode(1, 0x0A)
    val LINK_KEY_REPLY = opcode(1, 0x0B)
    val LINK_KEY_NEG_REPLY = opcode(1, 0x0C)
    val PIN_NEG_REPLY = opcode(1, 0x0E)
    val AUTH_REQUESTED = opcode(1, 0x11)
    val SET_ENCRYPTION = opcode(1, 0x13)
    val REMOTE_NAME_REQUEST = opcode(1, 0x19)
    val IO_CAP_REPLY = opcode(1, 0x2B)
    val USER_CONFIRM_REPLY = opcode(1, 0x2C)
    val USER_CONFIRM_NEG_REPLY = opcode(1, 0x2D)
    // Link policy (OGF 2)
    val WRITE_DEFAULT_LINK_POLICY = opcode(2, 0x0F)
    // Controller & baseband (OGF 3)
    val SET_EVENT_MASK = opcode(3, 0x01)
    val RESET = opcode(3, 0x03)
    val WRITE_LOCAL_NAME = opcode(3, 0x13)
    val READ_LOCAL_NAME = opcode(3, 0x14)
    val WRITE_PAGE_TIMEOUT = opcode(3, 0x18)
    val READ_SCAN_ENABLE = opcode(3, 0x19)
    val WRITE_SCAN_ENABLE = opcode(3, 0x1A)
    val READ_CLASS_OF_DEVICE = opcode(3, 0x23)
    val WRITE_CLASS_OF_DEVICE = opcode(3, 0x24)
    val WRITE_INQUIRY_MODE = opcode(3, 0x45)
    val READ_EIR = opcode(3, 0x51)
    val WRITE_EIR = opcode(3, 0x52)
    val READ_SSP_MODE = opcode(3, 0x55)
    val WRITE_SSP_MODE = opcode(3, 0x56)
    // Informational (OGF 4)
    val READ_LOCAL_VERSION = opcode(4, 0x01)
    val READ_LOCAL_FEATURES = opcode(4, 0x03)
    val READ_BUFFER_SIZE = opcode(4, 0x05)
    val READ_BD_ADDR = opcode(4, 0x09)

    // Events
    const val EV_INQUIRY_COMPLETE = 0x01
    const val EV_INQUIRY_RESULT = 0x02
    const val EV_CONNECTION_COMPLETE = 0x03
    const val EV_CONNECTION_REQUEST = 0x04
    const val EV_DISCONNECTION_COMPLETE = 0x05
    const val EV_AUTH_COMPLETE = 0x06
    const val EV_REMOTE_NAME = 0x07
    const val EV_ENCRYPTION_CHANGE = 0x08
    const val EV_COMMAND_COMPLETE = 0x0E
    const val EV_COMMAND_STATUS = 0x0F
    const val EV_NUM_COMPLETED = 0x13
    const val EV_PIN_REQUEST = 0x16
    const val EV_LINK_KEY_REQUEST = 0x17
    const val EV_LINK_KEY_NOTIFICATION = 0x18
    const val EV_INQUIRY_RESULT_RSSI = 0x22
    const val EV_EXT_INQUIRY_RESULT = 0x2F
    const val EV_IO_CAP_REQUEST = 0x31
    const val EV_IO_CAP_RESPONSE = 0x32
    const val EV_USER_CONFIRM_REQUEST = 0x33
    const val EV_SIMPLE_PAIRING_COMPLETE = 0x36

    fun command(opcode: Int, params: ByteArray = Bytes.EMPTY): ByteArray =
        Bytes.concat(Bytes.putLe16(opcode), byteArrayOf(params.size.toByte()), params)

    fun statusName(s: Int): String = when (s) {
        0x00 -> "success"; 0x01 -> "unknown command"; 0x02 -> "unknown connection"; 0x04 -> "page timeout"
        0x05 -> "authentication failure"; 0x06 -> "PIN or key missing"; 0x08 -> "connection timeout"
        0x09 -> "connection limit"; 0x0B -> "ACL exists"; 0x0C -> "command disallowed"
        0x0D -> "rejected: limited resources"; 0x0E -> "rejected: security"; 0x10 -> "connection accept timeout"
        0x13 -> "remote user terminated"; 0x16 -> "local host terminated"; 0x18 -> "pairing not allowed"
        0x22 -> "LMP response timeout"; 0x3D -> "MIC failure"; -1 -> "command timeout"
        else -> "0x%02x".format(s)
    }
}

/** Single-thread executor abstraction so the core never touches Android. All stack state lives on this thread. */
interface StackExecutor {
    fun post(r: () -> Unit)
    fun postDelayed(delayMs: Long, r: () -> Unit): Cancelable
    fun isStackThread(): Boolean
}

interface Cancelable { fun cancel() }

/**
 * HCI command queue (one outstanding command), ACL transmit with fragmentation and controller buffer
 * credits, ACL receive reassembly. Events other than command bookkeeping go to [onEvent].
 */
class HciCore(
    private val transport: HciTransport,
    private val exec: StackExecutor,
    private val log: BtLog,
    private val eventSink: (code: Int, params: ByteArray) -> Unit,
    private val l2capSink: (handle: Int, cid: Int, payload: ByteArray) -> Unit,
    private val closedSink: (String) -> Unit,
) : HciTransport.Listener {

    private class Cmd(val opcode: Int, val packet: ByteArray, val cb: ((Int, ByteArray) -> Unit)?)

    private val queue = ArrayDeque<Cmd>()
    private var inflight: Cmd? = null
    private var watchdog: Cancelable? = null

    var aclMaxLen = 339
    var aclCredits = 4
    private val aclQueue = ArrayDeque<ByteArray>()
    private val outstanding = HashMap<Int, Int>()
    private val aclHandleOfPacket = ArrayDeque<Int>()

    private class Reasm(var cid: Int, var total: Int, val buf: java.io.ByteArrayOutputStream)
    private val reasm = HashMap<Int, Reasm>()

    fun start() = transport.start(this)

    fun close() {
        watchdog?.cancel()
        transport.close()
    }

    // ---- listener (called from transport threads) ----
    override fun onEvent(packet: ByteArray) = exec.post { handleEvent(packet) }
    override fun onAcl(packet: ByteArray) = exec.post { handleAcl(packet) }
    override fun onClosed(reason: String) = exec.post { closedSink(reason) }

    // ---- commands ----
    fun command(opcode: Int, params: ByteArray = Bytes.EMPTY, cb: ((Int, ByteArray) -> Unit)? = null) {
        queue.add(Cmd(opcode, Hci.command(opcode, params), cb))
        pump()
    }

    private fun pump() {
        if (inflight != null) return
        val c = queue.poll() ?: return
        inflight = c
        transport.sendCommand(c.packet)
        watchdog?.cancel()
        watchdog = exec.postDelayed(5000) {
            if (inflight === c) {
                log.log("HCI: command 0x%04x timed out".format(c.opcode))
                inflight = null
                c.cb?.invoke(-1, Bytes.EMPTY)
                pump()
            }
        }
    }

    private fun finish(opcode: Int, status: Int, ret: ByteArray) {
        val c = inflight
        if (c != null && c.opcode == opcode) {
            inflight = null
            watchdog?.cancel()
            c.cb?.invoke(status, ret)
            pump()
        }
    }

    private fun handleEvent(p: ByteArray) {
        if (p.size < 2) return
        val code = Bytes.u8(p, 0)
        val len = Bytes.u8(p, 1)
        val params = p.copyOfRange(2, minOf(p.size, 2 + len))
        when (code) {
            Hci.EV_COMMAND_COMPLETE -> {
                if (params.size >= 3) {
                    val op = Bytes.le16(params, 1)
                    val ret = params.copyOfRange(3, params.size)
                    val status = if (ret.isNotEmpty()) Bytes.u8(ret, 0) else 0
                    finish(op, status, ret)
                }
            }
            Hci.EV_COMMAND_STATUS -> {
                if (params.size >= 4) {
                    val status = Bytes.u8(params, 0)
                    val op = Bytes.le16(params, 2)
                    // A failed status ends the command; a successful one is followed by its own event.
                    finish(op, status, Bytes.EMPTY)
                }
            }
            Hci.EV_NUM_COMPLETED -> {
                val n = Bytes.u8(params, 0)
                for (i in 0 until n) {
                    val h = Bytes.le16(params, 1 + i * 2) and 0x0FFF
                    val c = Bytes.le16(params, 1 + n * 2 + i * 2)
                    val o = outstanding[h] ?: 0
                    val used = minOf(o, c)
                    outstanding[h] = o - used
                    aclCredits += used
                }
                pumpAcl()
            }
            Hci.EV_DISCONNECTION_COMPLETE -> {
                if (params.size >= 4) {
                    val h = Bytes.le16(params, 1) and 0x0FFF
                    val o = outstanding.remove(h) ?: 0
                    aclCredits += o
                    reasm.remove(h)
                    val it = aclQueue.iterator()
                    // Drop queued packets for the dead handle
                    while (it.hasNext()) { val pk = it.next(); if ((Bytes.le16(pk, 0) and 0x0FFF) == h) it.remove() }
                }
                eventSink(code, params)
            }
            else -> eventSink(code, params)
        }
    }

    // ---- ACL ----
    fun sendL2cap(handle: Int, cid: Int, payload: ByteArray) {
        val pdu = Bytes.concat(Bytes.putLe16(payload.size), Bytes.putLe16(cid), payload)
        var off = 0
        var first = true
        while (off < pdu.size) {
            val n = minOf(aclMaxLen, pdu.size - off)
            val flags = if (first) 0x2000 else 0x1000 // PB 10 = first automatically-flushable (BR/EDR host->controller)
            val pk = Bytes.concat(Bytes.putLe16(handle or flags), Bytes.putLe16(n), pdu.copyOfRange(off, off + n))
            aclQueue.add(pk)
            off += n
            first = false
        }
        pumpAcl()
    }

    private fun pumpAcl() {
        while (aclCredits > 0 && aclQueue.isNotEmpty()) {
            val pk = aclQueue.poll()
            val h = Bytes.le16(pk, 0) and 0x0FFF
            aclCredits--
            outstanding[h] = (outstanding[h] ?: 0) + 1
            transport.sendAcl(pk)
        }
        if (aclQueue.isNotEmpty()) aclStallHook?.invoke("ACL queue waiting for controller credits: queued=${aclQueue.size} credits=$aclCredits outstanding=$outstanding")
    }

    /** Set by the stack to log ACL stalls (no Number Of Completed Packets from the controller). */
    var aclStallHook: ((String) -> Unit)? = null

    private fun handleAcl(p: ByteArray) {
        if (p.size < 4) return
        val hf = Bytes.le16(p, 0)
        val handle = hf and 0x0FFF
        val pb = (hf shr 12) and 3
        val dlen = Bytes.le16(p, 2)
        val data = p.copyOfRange(4, minOf(p.size, 4 + dlen))
        if (pb == 1) {
            val r = reasm[handle] ?: return
            r.buf.write(data)
            if (r.buf.size() >= r.total) {
                reasm.remove(handle)
                l2capSink(handle, r.cid, r.buf.toByteArray().copyOf(r.total))
            }
        } else {
            if (data.size < 4) return
            val total = Bytes.le16(data, 0)
            val cid = Bytes.le16(data, 2)
            val body = data.copyOfRange(4, data.size)
            if (body.size >= total) {
                l2capSink(handle, cid, body.copyOf(total))
            } else {
                val r = Reasm(cid, total, java.io.ByteArrayOutputStream())
                r.buf.write(body)
                reasm[handle] = r
            }
        }
    }
}
