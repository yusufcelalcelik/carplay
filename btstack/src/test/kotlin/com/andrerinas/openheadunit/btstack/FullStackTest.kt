package com.andrerinas.openheadunit.btstack

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A controller that answers every command, and a scripted "phone" that talks L2CAP/SDP/RFCOMM/AA to the real stack. */
class FakeController : HciTransport {
    lateinit var l: HciTransport.Listener
    val commands = LinkedBlockingQueue<ByteArray>()
    val acl = LinkedBlockingQueue<ByteArray>()
    private val statusOps = setOf(Hci.INQUIRY, Hci.CREATE_CONNECTION, Hci.DISCONNECT, Hci.ACCEPT_CONNECTION, Hci.REJECT_CONNECTION,
        Hci.AUTH_REQUESTED, Hci.SET_ENCRYPTION, Hci.REMOTE_NAME_REQUEST)

    override fun start(listener: HciTransport.Listener) { l = listener }
    override fun close() {}
    override fun sendAcl(packet: ByteArray) {
        acl.add(packet)
        // A real controller reports each transmitted packet back so the host can reuse the buffer.
        event(Hci.EV_NUM_COMPLETED, byteArrayOf(1) + Bytes.putLe16(Bytes.le16(packet, 0) and 0x0FFF) + Bytes.putLe16(1))
    }
    override fun sendCommand(packet: ByteArray) {
        commands.add(packet)
        val op = Bytes.le16(packet, 0)
        if (op in statusOps) event(Hci.EV_COMMAND_STATUS, byteArrayOf(0, 1) + Bytes.putLe16(op))
        else {
            val ret = when (op) {
                Hci.READ_BD_ADDR -> byteArrayOf(0) + BdAddr.toWire("04:7F:0E:2D:31:F5")
                Hci.READ_BUFFER_SIZE -> byteArrayOf(0) + Bytes.putLe16(339) + byteArrayOf(64) + Bytes.putLe16(8) + Bytes.putLe16(1)
                Hci.READ_LOCAL_NAME -> byteArrayOf(0) + "Fiorino Auto".toByteArray() + ByteArray(8)
                else -> byteArrayOf(0) + ByteArray(8)
            }
            event(Hci.EV_COMMAND_COMPLETE, byteArrayOf(1) + Bytes.putLe16(op) + ret)
        }
    }

    fun event(code: Int, params: ByteArray) = l.onEvent(Bytes.concat(byteArrayOf(code.toByte(), params.size.toByte()), params))
    fun aclIn(handle: Int, cid: Int, payload: ByteArray) =
        l.onAcl(Bytes.concat(Bytes.putLe16(handle or 0x2000), Bytes.putLe16(payload.size + 4), Bytes.putLe16(payload.size), Bytes.putLe16(cid), payload))

    fun nextCommand(op: Int, timeoutMs: Long = 3000): ByteArray {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val c = commands.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (Bytes.le16(c, 0) == op) return c
        }
        fail("no HCI command 0x%04x sent".format(op)); throw IllegalStateException()
    }

    /** Next L2CAP SDU (cid, payload) the stack sent. */
    fun nextL2cap(timeoutMs: Long = 3000): Pair<Int, ByteArray> {
        val p = acl.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: run { fail("no ACL data from stack"); throw IllegalStateException() }
        return Pair(Bytes.le16(p, 6), p.copyOfRange(8, p.size))
    }
}

class FullStackTest {
    @get:org.junit.Rule val dump = object : org.junit.rules.TestWatcher() {
        override fun failed(e: Throwable?, description: org.junit.runner.Description?) { System.err.println("--- stack log ---\n" + logs.joinToString("\n")) }
    }
    private val phone = "11:22:33:44:55:66"
    private val handle = 0x0001
    private val ctl = FakeController()
    private val logs = CopyOnWriteArrayList<String>()
    private val store = MemoryLinkKeyStore()
    private val aaStreams = LinkedBlockingQueue<BtChannel>()
    private var lastState = BtDongleState.STARTING
    private val serialChannels = LinkedBlockingQueue<String>()

    private fun stack(config: BtDongleConfig = BtDongleConfig()) = BtDongleStack(ctl, store, config, object : BtLog { override fun log(message: String) { logs.add(message) } },
        object : BtDongleListener {
            override fun onState(state: BtDongleState, detail: String) { lastState = state }
            override fun onAaChannel(ch: BtChannel, peer: String) { aaStreams.add(ch) }
            override fun onSerialChannel(ch: BtChannel, peer: String) { serialChannels.add(peer) }
        })

    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(10) }
        fail("timeout waiting for $what; log:\n" + logs.joinToString("\n"))
    }

    // phone side helpers -----------------------------------------------------------
    private var sig = 1
    private fun signal(code: Int, data: ByteArray): Int { val id = sig++; ctl.aclIn(handle, 1, L2cap.signal(code, id, data)); return id }

    /** Reads signalling commands from the stack until [code] shows up, answering config requests on the way. */
    private fun expectSignal(code: Int): L2cap.Signal {
        repeat(20) {
            val (cid, p) = ctl.nextL2cap()
            if (cid == 1) for (s in L2cap.parseSignals(p)) if (s.code == code) return s
        }
        fail("no signalling code $code"); throw IllegalStateException()
    }

    /** Opens an L2CAP channel from the phone to [psm]; returns the stack's cid. */
    private fun openChannel(psm: Int, phoneCid: Int): Int {
        signal(L2cap.CONN_REQ, Bytes.putLe16(psm) + Bytes.putLe16(phoneCid))
        val rsp = expectSignal(L2cap.CONN_RSP)
        val ourCid = Bytes.le16(rsp.data, 0)
        assertEquals(0, Bytes.le16(rsp.data, 4))
        val req = expectSignal(L2cap.CONF_REQ)            // the stack's own configuration request
        // phone configures its direction (MTU 672) and accepts ours
        signal(L2cap.CONF_REQ, Bytes.putLe16(ourCid) + Bytes.putLe16(0) + L2cap.mtuOption(672))
        expectSignal(L2cap.CONF_RSP)
        ctl.aclIn(handle, 1, L2cap.signal(L2cap.CONF_RSP, req.id, Bytes.putLe16(ourCid) + Bytes.putLe16(0) + Bytes.putLe16(0)))
        return ourCid
    }

    private fun bringUpAndPair() {
        val s = stack(); s.start()
        waitFor("READY") { lastState == BtDongleState.READY }
        ctl.event(Hci.EV_CONNECTION_REQUEST, BdAddr.toWire(phone) + byteArrayOf(0x0C, 0x02, 0x5A, 1))
        ctl.nextCommand(Hci.ACCEPT_CONNECTION)
        ctl.event(Hci.EV_CONNECTION_COMPLETE, byteArrayOf(0) + Bytes.putLe16(handle) + BdAddr.toWire(phone) + byteArrayOf(1, 0))
        ctl.event(Hci.EV_IO_CAP_REQUEST, BdAddr.toWire(phone))
        val io = ctl.nextCommand(Hci.IO_CAP_REPLY)
        assertEquals(1, io[3 + 6].toInt())   // DisplayYesNo
        ctl.event(Hci.EV_USER_CONFIRM_REQUEST, BdAddr.toWire(phone) + Bytes.putLe16(0x1234) + Bytes.putLe16(0))
        ctl.nextCommand(Hci.USER_CONFIRM_REPLY)
        ctl.event(Hci.EV_LINK_KEY_NOTIFICATION, BdAddr.toWire(phone) + ByteArray(16) { (it + 1).toByte() } + byteArrayOf(5))
        waitFor("key stored") { store.get(phone) != null }
        // Bonding alone does not make a device the phone to dial (a Mac may bond too).
        assertNull(store.lastPeer())
        waitFor("PHONE_CONNECTED") { lastState == BtDongleState.PHONE_CONNECTED }
    }

    @Test fun initProgramsControllerAsDiscoverableCarKit() {
        val s = stack(); s.start()
        waitFor("READY") { lastState == BtDongleState.READY }
        val sent = ctl.commands.toList().associateBy { Bytes.le16(it, 0) }
        assertTrue(sent.containsKey(Hci.RESET))
        assertEquals("03", Bytes.hex(sent[Hci.WRITE_SCAN_ENABLE]!!, 3, 1))
        assertEquals("01", Bytes.hex(sent[Hci.WRITE_SSP_MODE]!!, 3, 1))
        assertEquals("200464", Bytes.hex(sent[Hci.WRITE_CLASS_OF_DEVICE]!!, 3, 3))
        assertTrue(String(sent[Hci.WRITE_LOCAL_NAME]!!, 3, 12) == "Fiorino Auto")
        val eir = sent[Hci.WRITE_EIR]!!
        assertTrue(Bytes.hex(eir).contains(Bytes.hex(SdpRecords.AA_UUID.bytes.reversedArray())))
    }

    @Test fun pairingStoresLinkKeyAndAutoConfirms() { bringUpAndPair() }

    @Test fun phoneFindsAndroidAutoRecordThroughSdp() {
        bringUpAndPair()
        val ourCid = openChannel(Sdp.PSM, 0x0040)
        val pattern = Sdp.encode(Sdp.seq(SdpRecords.AA_UUID))
        val attrs = Sdp.encode(Sdp.seq(Sdp.u32(0x0000FFFFL)))
        val params = pattern + Bytes.putBe16(0xFFFF) + attrs + byteArrayOf(0)
        ctl.aclIn(handle, ourCid, byteArrayOf(Sdp.SEARCH_ATTR_REQ.toByte()) + Bytes.putBe16(7) + Bytes.putBe16(params.size) + params)
        val (cid, rsp) = ctl.nextL2cap()
        assertEquals(0x0040, cid)
        assertEquals(Sdp.SEARCH_ATTR_RSP, Bytes.u8(rsp, 0))
        assertEquals(7, Bytes.be16(rsp, 1))
        val count = Bytes.be16(rsp, 5)
        val (top, _) = Sdp.decode(rsp.copyOfRange(7, 7 + count), 0)
        val rec = (top as De.Seq).items.single() as De.Seq
        val protoIdx = rec.items.indexOfFirst { it is De.UInt && it.value == Sdp.ATTR_PROTOCOLS.toLong() }
        assertEquals(listOf(8), Sdp.rfcommChannels(rec.items[protoIdx + 1]))
        assertEquals(0, Bytes.u8(rsp, 7 + count))   // no continuation
    }

    @Test fun sdpContinuationWhenPhoneLimitsByteCount() {
        bringUpAndPair()
        val ourCid = openChannel(Sdp.PSM, 0x0040)
        val pattern = Sdp.encode(Sdp.seq(Sdp.uuid16(0x1002).let { SdpRecords.AA_UUID }))
        val attrs = Sdp.encode(Sdp.seq(Sdp.u32(0x0000FFFFL)))
        var cont = byteArrayOf(0)
        val acc = java.io.ByteArrayOutputStream()
        var rounds = 0
        do {
            val params = pattern + Bytes.putBe16(20) + attrs + cont
            ctl.aclIn(handle, ourCid, byteArrayOf(Sdp.SEARCH_ATTR_REQ.toByte()) + Bytes.putBe16(9 + rounds) + Bytes.putBe16(params.size) + params)
            val (_, rsp) = ctl.nextL2cap()
            val n = Bytes.be16(rsp, 5)
            assertTrue(n <= 20)
            acc.write(rsp, 7, n)
            val cl = Bytes.u8(rsp, 7 + n)
            cont = rsp.copyOfRange(7 + n, 7 + n + 1 + cl)
            rounds++
        } while (cl != 0 && rounds < 30)
        assertTrue(rounds > 2)
        val (top, _) = Sdp.decode(acc.toByteArray(), 0)
        assertTrue(SdpRecords.AA_UUID in Sdp.uuidsIn(top))
    }

    @Test fun phoneOpensAaRfcommAndRunsWirelessHandshake() {
        bringUpAndPair()
        val ourCid = openChannel(L2cap.PSM_RFCOMM, 0x0041)
        fun uihToStack(dlci: Int, data: ByteArray, credits: Int? = null) =
            ctl.aclIn(handle, ourCid, RfcommFrames.encode(dlci, 1, RfcommFrames.UIH, credits != null, data, credits))
        fun nextRfcomm(): RfcommFrames.Frame {
            while (true) {
                val (cid, p) = ctl.nextL2cap()
                if (cid == 0x0041) return RfcommFrames.decode(p) { true }!!
            }
        }
        // multiplexer
        ctl.aclIn(handle, ourCid, RfcommFrames.encode(0, 1, RfcommFrames.SABM, true))
        assertEquals(RfcommFrames.UA, nextRfcomm().control)
        // parameter negotiation for channel 8 = DLCI 16, credit based
        val pn = byteArrayOf(0x83.toByte(), 0x11, 16, 0xF0.toByte(), 0, 0) + Bytes.putLe16(300) + byteArrayOf(0, 7)
        uihToStack(0, pn)
        val pnRsp = nextRfcomm()
        assertEquals(0, pnRsp.dlci)
        assertEquals(0x81, pnRsp.data[0].toInt() and 0xFF)  // PN response
        assertEquals(0xE0, pnRsp.data[3].toInt() and 0xFF)
        ctl.aclIn(handle, ourCid, RfcommFrames.encode(16, 1, RfcommFrames.SABM, true))
        var f = nextRfcomm()
        assertEquals(RfcommFrames.UA, f.control); assertEquals(16, f.dlci)
        val ch = aaStreams.poll(3, TimeUnit.SECONDS) ?: fail("no AA channel").let { throw IllegalStateException() }
        val server = AaHandshakeServer(ch, AaWifiInfo("192.168.49.1", 5288, "DIRECT-ab-Fiorino", "pass1234", "02:11:22:33:44:55"), object : BtLog { override fun log(message: String) { logs.add(message) } })
        server.start()
        // collect AA frames the stack sends on DLCI 16 (skip MSC on DLCI 0)
        val aaBuf = java.io.ByteArrayOutputStream()
        fun nextAa(): Pair<Int, ByteArray> {
            repeat(10) {
                val p = AaFraming.drain(aaBuf); if (p.isNotEmpty()) { // put back the rest
                    val first = p[0]; p.drop(1).forEach { aaBuf.write(AaFraming.frame(it.first, it.second)) }; return first }
                val fr = nextRfcomm()
                if (fr.dlci == 16 && fr.data.isNotEmpty()) aaBuf.write(fr.data)
            }
            fail("no AA frame"); throw IllegalStateException()
        }
        val (t0, p0) = nextAa()
        assertEquals(AaType.VERSION_REQUEST, t0)
        assertEquals(4L, (MiniProto.parse(p0)[0] as MiniProto.Field.Varint).value)
        uihToStack(16, AaFraming.frame(AaType.VERSION_RESPONSE, MiniProto.Writer().varint(1, 1).varint(2, 7).build()))
        val (t1, p1) = nextAa()
        assertEquals(AaType.START_REQUEST, t1)
        assertEquals("192.168.49.1", (MiniProto.parse(p1)[0] as MiniProto.Field.Bytes).text)
        uihToStack(16, AaFraming.frame(AaType.INFO_REQUEST, ByteArray(0)))
        val (t2, p2) = nextAa()
        assertEquals(AaType.INFO_RESPONSE, t2)
        assertEquals("DIRECT-ab-Fiorino", (MiniProto.parse(p2)[0] as MiniProto.Field.Bytes).text)
        uihToStack(16, AaFraming.frame(AaType.CONNECT_STATUS, MiniProto.Writer().varint(1, 0).build()))
        waitFor("status noted") { server.reachedStatus == 0 }
        assertEquals(BtDongleState.AA_CONNECTED, lastState)
    }

    @Test fun scoRequestsAreRefusedSoCallsNeverRouteAudioHere() {
        val s = stack(); s.start()
        waitFor("READY") { lastState == BtDongleState.READY }
        ctl.event(Hci.EV_CONNECTION_REQUEST, BdAddr.toWire(phone) + byteArrayOf(0x0C, 0x02, 0x5A, 0))
        val rej = ctl.nextCommand(Hci.REJECT_CONNECTION)
        assertEquals(0x0D, rej[3 + 6].toInt())
    }

    @Test fun macAndPhoneCanBeConnectedAtOnceAndMacGetsTheSerialConsole() {
        bringUpAndPair()
        val mac = "AA:BB:CC:DD:EE:01"; val macHandle = 2
        ctl.event(Hci.EV_CONNECTION_REQUEST, BdAddr.toWire(mac) + byteArrayOf(0x0C, 0x01, 0x1A, 1))
        ctl.nextCommand(Hci.ACCEPT_CONNECTION)
        ctl.event(Hci.EV_CONNECTION_COMPLETE, byteArrayOf(0) + Bytes.putLe16(macHandle) + BdAddr.toWire(mac) + byteArrayOf(1, 0))
        // Mac opens RFCOMM and the serial channel while the phone's link stays up
        ctl.aclIn(macHandle, 1, L2cap.signal(L2cap.CONN_REQ, 1, Bytes.putLe16(3) + Bytes.putLe16(0x0050)))
        var ourCid = -1
        while (ourCid < 0) { val (c, p) = ctl.nextL2cap(); if (c == 1) for (sg in L2cap.parseSignals(p)) if (sg.code == L2cap.CONN_RSP && ourCid < 0) ourCid = Bytes.le16(sg.data, 0) }
        ctl.aclIn(macHandle, 1, L2cap.signal(L2cap.CONF_REQ, 2, Bytes.putLe16(ourCid) + Bytes.putLe16(0) + L2cap.mtuOption(672)))
        ctl.aclIn(macHandle, 1, L2cap.signal(L2cap.CONF_RSP, 1, Bytes.putLe16(ourCid) + Bytes.putLe16(0) + Bytes.putLe16(0)))
        ctl.aclIn(macHandle, ourCid, RfcommFrames.encode(0, 1, RfcommFrames.SABM, true))
        ctl.aclIn(macHandle, ourCid, RfcommFrames.encode(18, 1, RfcommFrames.SABM, true))   // channel 9 -> DLCI 18
        waitFor("serial channel") { serialChannels.size == 1 }
        assertEquals(mac, serialChannels.peek())
        assertNull(aaStreams.peek())
        assertTrue(logs.any { it.contains("opened the serial debug console") })
    }

    @Test fun unknownPsmIsRefused() {
        bringUpAndPair()
        signal(L2cap.CONN_REQ, Bytes.putLe16(0x0019) + Bytes.putLe16(0x0050))
        val rsp = expectSignal(L2cap.CONN_RSP)
        assertEquals(2, Bytes.le16(rsp.data, 4))
    }

    @Test fun storedKeyAnswersLinkKeyRequestAndUnknownDeviceGetsNegativeReply() {
        store.put(phone, ByteArray(16) { 9 }, 5)
        val s = stack(); s.start()
        waitFor("READY") { lastState == BtDongleState.READY }
        ctl.event(Hci.EV_LINK_KEY_REQUEST, BdAddr.toWire(phone))
        val rep = ctl.nextCommand(Hci.LINK_KEY_REPLY)
        assertEquals(9, rep[3 + 6].toInt())
        ctl.event(Hci.EV_LINK_KEY_REQUEST, BdAddr.toWire("AA:AA:AA:AA:AA:AA"))
        ctl.nextCommand(Hci.LINK_KEY_NEG_REPLY)
    }

    @Test fun knownPhoneIsDialledAfterInit() {
        store.put(phone, ByteArray(16) { 9 }, 5); store.setLastPeer(phone)
        val s = stack(); s.start()
        val c = ctl.nextCommand(Hci.CREATE_CONNECTION, 8000)
        assertEquals(phone, BdAddr.fromWire(c, 3))
    }

    @Test fun withoutHfpRecordTheControllerIsNotATelephonyDevice() {
        val s = stack(BtDongleConfig(advertiseHfp = false, wakeMode = WakeMode.ACL_ONLY)); s.start()
        waitFor("READY") { lastState == BtDongleState.READY }
        val sent = ctl.commands.toList().associateBy { Bytes.le16(it, 0) }
        // 0x240420 little endian: no Telephony service bit (0x400000), still Audio + Rendering, Audio/Video, Car audio.
        assertEquals("200424", Bytes.hex(sent[Hci.WRITE_CLASS_OF_DEVICE]!!, 3, 3))
        val eir = Bytes.hex(sent[Hci.WRITE_EIR]!!)
        assertFalse(eir.contains("1e11"))   // Hands-Free 0x111E in the EIR 16-bit UUID list
        assertTrue(eir.contains(Bytes.hex(SdpRecords.AA_UUID.bytes.reversedArray())))
    }

    @Test fun aclOnlyWakeDialsButOpensNoProfile() {
        store.put(phone, ByteArray(16) { 9 }, 5); store.setLastPeer(phone)
        val s = stack(BtDongleConfig(advertiseHfp = false, wakeMode = WakeMode.ACL_ONLY)); s.start()
        ctl.nextCommand(Hci.CREATE_CONNECTION, 8000)
        ctl.event(Hci.EV_CONNECTION_COMPLETE, byteArrayOf(0) + Bytes.putLe16(handle) + BdAddr.toWire(phone) + byteArrayOf(1, 0))
        ctl.nextCommand(Hci.AUTH_REQUESTED)
        ctl.event(Hci.EV_AUTH_COMPLETE, byteArrayOf(0) + Bytes.putLe16(handle))
        ctl.nextCommand(Hci.SET_ENCRYPTION)
        ctl.event(Hci.EV_ENCRYPTION_CHANGE, byteArrayOf(0) + Bytes.putLe16(handle) + byteArrayOf(1))
        waitFor("acl-only log") { logs.any { it.contains("ACL-only wake") } }
        assertFalse(logs.any { it.contains("asking its SDP for the hands-free gateway") })
    }

    @Test fun noneWakeNeverDials() {
        store.put(phone, ByteArray(16) { 9 }, 5); store.setLastPeer(phone)
        val s = stack(BtDongleConfig(wakeMode = WakeMode.NONE)); s.start()
        waitFor("READY") { lastState == BtDongleState.READY }
        Thread.sleep(3600)
        assertFalse(ctl.commands.toList().any { Bytes.le16(it, 0) == Hci.CREATE_CONNECTION })
    }

    @Test fun automaticWakeRequestsAreHeldBackByTheBackoffButNamedOnesGoThrough() {
        store.put(phone, ByteArray(16) { 9 }, 5); store.setLastPeer(phone)
        val s = stack(); s.start()
        ctl.nextCommand(Hci.CREATE_CONNECTION, 8000)               // the first dial after init
        // Dial failed (page timeout): the controller reports a failed outgoing connection.
        ctl.event(Hci.EV_CONNECTION_COMPLETE, byteArrayOf(0x04) + Bytes.putLe16(0) + BdAddr.toWire(phone) + byteArrayOf(1, 0))
        s.wakePhone(null)                                           // the app's poke, far inside the 10 s backoff
        Thread.sleep(400)
        waitFor("held back") { logs.any { it.contains("wake request held back") } }
        s.wakePhone(phone)                                          // named: dials at once
        ctl.nextCommand(Hci.CREATE_CONNECTION, 3000)
    }

    @Test fun hfpUntilAaClosesOnlyTheHandsFreeChannelWhenAndroidAutoOpens() {
        val st = stack(BtDongleConfig(wakeMode = WakeMode.HFP_UNTIL_AA)); st.start()
        waitFor("READY") { lastState == BtDongleState.READY }
        ctl.event(Hci.EV_CONNECTION_REQUEST, BdAddr.toWire(phone) + byteArrayOf(0x0C, 0x02, 0x5A, 1))
        ctl.nextCommand(Hci.ACCEPT_CONNECTION)
        ctl.event(Hci.EV_CONNECTION_COMPLETE, byteArrayOf(0) + Bytes.putLe16(handle) + BdAddr.toWire(phone) + byteArrayOf(1, 0))
        val ourCid = openChannel(L2cap.PSM_RFCOMM, 0x0041)
        fun nextRfcomm(): RfcommFrames.Frame {
            while (true) { val (cid, p) = ctl.nextL2cap(); if (cid == 0x0041) return RfcommFrames.decode(p) { true }!! }
        }
        ctl.aclIn(handle, ourCid, RfcommFrames.encode(0, 1, RfcommFrames.SABM, true))
        assertEquals(RfcommFrames.UA, nextRfcomm().control)
        fun open(dlci: Int) {
            val pn = byteArrayOf(0x83.toByte(), 0x11, dlci.toByte(), 0xF0.toByte(), 0, 0) + Bytes.putLe16(300) + byteArrayOf(0, 7)
            ctl.aclIn(handle, ourCid, RfcommFrames.encode(0, 1, RfcommFrames.UIH, false, pn))
            ctl.aclIn(handle, ourCid, RfcommFrames.encode(dlci, 1, RfcommFrames.SABM, true))
        }
        open(14)                                   // hands-free, channel 7
        waitFor("HFP started") { logs.any { it.contains("hands-free channel to") && it.contains("is open") } }
        open(16)                                   // Android Auto, channel 8
        var disc: RfcommFrames.Frame? = null
        repeat(40) { if (disc == null) { val f = runCatching { nextRfcomm() }.getOrNull(); if (f != null && f.control == RfcommFrames.DISC) disc = f } }
        assertEquals(14, disc?.dlci)
        assertTrue(logs.any { it.contains("closing the hands-free channel") })
        assertFalse(logs.any { it.contains("closing DLCI 16") })
    }
}
