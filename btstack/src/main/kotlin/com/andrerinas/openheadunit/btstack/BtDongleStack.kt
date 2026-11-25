package com.andrerinas.openheadunit.btstack

/**
 * The whole host stack for one USB Bluetooth controller. Everything runs on [exec]; public methods
 * hop onto it. Typical use: [start], then let the phone pair and connect, or call [wakePhone] to dial it.
 */
class BtDongleStack(
    private val transport: HciTransport,
    private val store: LinkKeyStore,
    private val config: BtDongleConfig,
    private val log: BtLog,
    private val listener: BtDongleListener,
    private val exec: ThreadStackExecutor = ThreadStackExecutor(),
) : BtStack {
    private class Acl(val handle: Int, val addr: String, val incoming: Boolean) {
        lateinit var l2: L2capLink
        var mux: RfcommMux? = null
        var outboundFlow = false
        var hfp: HfpHandsFree? = null
        var hfpStarted = false
        /** The open hands-free channel, while there is one (HFP_UNTIL_AA closes it again). */
        var hfpCh: RfcommChannel? = null
    }

    private val hci = HciCore(transport, exec, log, ::onHciEvent, ::onL2cap, ::onTransportClosed)
    private val links = HashMap<Int, Acl>()
    private val byAddr = HashMap<String, Acl>()
    private val pendingOutgoing = HashSet<String>()
    private val names = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Class of device of each incoming peer; only phones (major class 2) may become the dial target. */
    private val peerCod = HashMap<String, Int>()
    private var pairingWatchdog: Cancelable? = null
    private val records = listOfNotNull(
        SdpRecords.androidAutoWireless(0x00010001, config.aaChannel),
        if (config.effectiveAdvertiseHfp) SdpRecords.handsFree(0x00010002, config.hfpChannel) else null,
        SdpRecords.serialPort(0x00010003, config.sppChannel),
    )
    override var localAddress: String = "?"
        private set
    @Volatile override var state: BtDongleState = BtDongleState.STARTING
        private set
    @Volatile override var phoneAddress: String? = null
        private set
    private var stopped = false
    private var wakeJob: Cancelable? = null
    private val wakeBackoff = WakeBackoff()
    private var lastWakeAt = 0L
    private var wakeThrottleLogged = false
    /** Receives scan results while an inquiry runs (harness). */
    var inquirySink: ((addr: String, cod: Int, name: String?) -> Unit)? = null

    /** The phone's Bluetooth name once the stack has asked for it. Safe from any thread. */
    override fun peerName(addr: String): String? = names[addr]

    // ------------------------------------------------------------------ lifecycle

    override fun start() { exec.post {
        setState(BtDongleState.STARTING, "initialising controller")
        hci.start()
        initController()
    } }

    override fun stop() {
        exec.post {
            stopped = true
            wakeJob?.cancel()
            for (a in links.values.toList()) hci.command(Hci.DISCONNECT, Bytes.concat(Bytes.putLe16(a.handle), byteArrayOf(0x13)))
            hci.command(Hci.WRITE_SCAN_ENABLE, byteArrayOf(0))
            setState(BtDongleState.STOPPED, "stopped")
            exec.postDelayed(400) { hci.close(); exec.shutdown() }
        }
    }

    private fun setState(s: BtDongleState, detail: String) {
        state = s
        log.log("STATE: $s - $detail")
        listener.onState(s, detail)
    }

    /** PAIRING must never stick: if nothing settles it within 30 s the state follows the real links. */
    private fun enterPairing(detail: String) {
        setState(BtDongleState.PAIRING, detail)
        pairingWatchdog?.cancel()
        pairingWatchdog = exec.postDelayed(30_000) {
            if (state == BtDongleState.PAIRING && !stopped) {
                if (links.isEmpty()) setState(BtDongleState.READY, "pairing timed out, discoverable as '${config.localName}'")
                else setState(BtDongleState.PHONE_CONNECTED, "link up, no service opened")
            }
        }
    }

    private fun linkSecured(addr: String) {
        if (state == BtDongleState.PAIRING) setState(BtDongleState.PHONE_CONNECTED, "link to ${names[addr] ?: addr} authenticated")
    }

    private fun isPhone(addr: String): Boolean = ((peerCod[addr] ?: 0) shr 8) and 0x1F == 2

    private fun onTransportClosed(reason: String) {
        if (!stopped) {
            log.log("HCI: transport closed ($reason)")
            setState(BtDongleState.FAILED, "USB link lost: $reason")
        }
    }

    // ------------------------------------------------------------------ controller init

    private class Step(val name: String, val opcode: Int, val params: ByteArray, val critical: Boolean = true, val after: ((ByteArray) -> Unit)? = null)

    private fun name248(): ByteArray {
        val b = ByteArray(248)
        val n = config.localName.toByteArray(Charsets.UTF_8)
        System.arraycopy(n, 0, b, 0, minOf(n.size, 247))
        return b
    }

    private fun eir(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val name = config.localName.toByteArray(Charsets.UTF_8).let { if (it.size > 40) it.copyOf(40) else it }
        out.write(name.size + 1); out.write(0x09); out.write(name)
        if (config.effectiveAdvertiseHfp) { out.write(1 + 2 * 1); out.write(0x03); out.write(Bytes.putLe16(SdpRecords.HFP_HF)) }
        out.write(17); out.write(0x07); out.write(SdpRecords.AA_UUID.bytes.reversedArray())
        val b = ByteArray(240)
        val d = out.toByteArray()
        System.arraycopy(d, 0, b, 0, d.size)
        return b
    }

    private fun initController() {
        val cod = config.effectiveClassOfDevice
        val steps = ArrayList<Step>()
        steps += Step("Reset", Hci.RESET, Bytes.EMPTY)
        steps += Step("Read local version", Hci.READ_LOCAL_VERSION, Bytes.EMPTY, false) { r ->
            if (r.size >= 9) log.log("HCI: controller HCI ${Bytes.u8(r, 1)} rev 0x%04x, LMP ${Bytes.u8(r, 4)}, manufacturer ${Bytes.le16(r, 5)}, LMP subversion 0x%04x".format(Bytes.le16(r, 2), Bytes.le16(r, 7)))
        }
        steps += Step("Read BD_ADDR", Hci.READ_BD_ADDR, Bytes.EMPTY) { r ->
            if (r.size >= 7) { localAddress = BdAddr.fromWire(r, 1); log.log("HCI: controller address $localAddress") }
        }
        steps += Step("Read buffer size", Hci.READ_BUFFER_SIZE, Bytes.EMPTY) { r ->
            if (r.size >= 8) {
                hci.aclMaxLen = Bytes.le16(r, 1).coerceIn(27, 1021)
                hci.aclCredits = Bytes.le16(r, 4).coerceAtLeast(1)
                var lastStallLog = 0L
                hci.aclStallHook = { msg -> val now = System.currentTimeMillis(); if (now - lastStallLog > 1000) { lastStallLog = now; log.log("HCI: $msg") } }
                log.log("HCI: ACL buffers: ${hci.aclCredits} x ${hci.aclMaxLen} bytes")
            }
        }
        steps += Step("Set event mask", Hci.SET_EVENT_MASK, Bytes.fromHex("fffffbff07f8bf3d"))
        steps += Step("Write local name", Hci.WRITE_LOCAL_NAME, name248())
        steps += Step("Write class of device", Hci.WRITE_CLASS_OF_DEVICE, byteArrayOf(cod.toByte(), (cod shr 8).toByte(), (cod shr 16).toByte()))
        steps += Step("Write SSP mode", Hci.WRITE_SSP_MODE, byteArrayOf(1))
        steps += Step("Write inquiry mode", Hci.WRITE_INQUIRY_MODE, byteArrayOf(2), false)
        steps += Step("Write EIR", Hci.WRITE_EIR, Bytes.concat(byteArrayOf(0), eir()), false)
        steps += Step("Write page timeout", Hci.WRITE_PAGE_TIMEOUT, Bytes.putLe16(0x4000), false)
        steps += Step("Write link policy", Hci.WRITE_DEFAULT_LINK_POLICY, Bytes.putLe16(0x0001), false)
        steps += Step("Write scan enable (inquiry + page)", Hci.WRITE_SCAN_ENABLE, byteArrayOf(3))
        // Read back what matters so the log proves the controller took it.
        steps += Step("Read local name", Hci.READ_LOCAL_NAME, Bytes.EMPTY, false) { r ->
            if (r.size > 1) log.log("HCI: readback name='${String(r, 1, r.size - 1, Charsets.UTF_8).trimEnd('\u0000')}'")
        }
        steps += Step("Read class of device", Hci.READ_CLASS_OF_DEVICE, Bytes.EMPTY, false) { r ->
            if (r.size >= 4) log.log("HCI: readback class of device=0x%06x".format(Bytes.u8(r, 1) or (Bytes.u8(r, 2) shl 8) or (Bytes.u8(r, 3) shl 16)))
        }
        steps += Step("Read scan enable", Hci.READ_SCAN_ENABLE, Bytes.EMPTY, false) { r ->
            if (r.size >= 2) log.log("HCI: readback scan enable=${Bytes.u8(r, 1)} (3 = discoverable + connectable)")
        }
        steps += Step("Read SSP mode", Hci.READ_SSP_MODE, Bytes.EMPTY, false) { r ->
            if (r.size >= 2) log.log("HCI: readback simple pairing mode=${Bytes.u8(r, 1)}")
        }
        steps += Step("Read EIR", Hci.READ_EIR, Bytes.EMPTY, false) { r ->
            if (r.size >= 3) log.log("HCI: readback EIR (${r.size - 2} bytes) ${Bytes.hex(r, 2, minOf(r.size - 2, 60))}...")
        }
        runSteps(steps, 0)
    }

    private fun runSteps(steps: List<Step>, i: Int) {
        if (i >= steps.size) {
            setState(BtDongleState.READY, "discoverable as '${config.localName}' (${localAddress}), waiting for the phone")
            val known = store.lastPeer()
            if (known != null) {
                phoneAddress = known
                log.log("STACK: known phone $known, will dial it")
                scheduleWake(3000)
            }
            return
        }
        val s = steps[i]
        hci.command(s.opcode, s.params) { status, ret ->
            if (status != 0) {
                log.log("HCI: ${s.name} failed: ${Hci.statusName(status)}")
                if (s.critical) { setState(BtDongleState.FAILED, "controller refused '${s.name}': ${Hci.statusName(status)}"); return@command }
            } else {
                log.log("HCI: ${s.name} ok")
                s.after?.invoke(ret)
            }
            runSteps(steps, i + 1)
        }
    }

    // ------------------------------------------------------------------ events

    private fun onHciEvent(code: Int, p: ByteArray) {
        try {
            handleEvent(code, p)
        } catch (e: IndexOutOfBoundsException) {
            log.log("HCI: truncated event 0x%02x ${Bytes.hex(p)}".format(code))
        }
    }

    private fun handleEvent(code: Int, p: ByteArray) {
        when (code) {
            Hci.EV_CONNECTION_REQUEST -> {
                val addr = BdAddr.fromWire(p, 0)
                val cod = Bytes.u8(p, 6) or (Bytes.u8(p, 7) shl 8) or (Bytes.u8(p, 8) shl 16)
                val type = Bytes.u8(p, 9)
                if (type != 1) {
                    log.log("HCI: $addr asked for a SCO/eSCO audio link (type $type); refusing, this stack carries no call audio")
                    hci.command(Hci.REJECT_CONNECTION, Bytes.concat(BdAddr.toWire(addr), byteArrayOf(0x0D)))
                } else {
                    log.log("HCI: incoming connection from $addr class 0x%06x, accepting".format(cod))
                    peerCod[addr] = cod
                    if (state == BtDongleState.READY) enterPairing("$addr is connecting")
                    hci.command(Hci.ACCEPT_CONNECTION, Bytes.concat(BdAddr.toWire(addr), byteArrayOf(0x01)))
                }
            }
            Hci.EV_CONNECTION_COMPLETE -> {
                val status = Bytes.u8(p, 0)
                val handle = Bytes.le16(p, 1) and 0x0FFF
                val addr = BdAddr.fromWire(p, 3)
                val type = Bytes.u8(p, 9)
                val wasOutgoing = pendingOutgoing.remove(addr)
                if (type != 1) { log.log("HCI: SCO link event type $type status ${Hci.statusName(status)}"); return }
                if (status != 0) {
                    log.log("HCI: connection to $addr failed: ${Hci.statusName(status)}")
                    if (wasOutgoing) scheduleWake(nextWakeDelay())
                    return
                }
                val acl = Acl(handle, addr, !wasOutgoing)
                if (!wasOutgoing) phoneIsNear("$addr connected to us")
                acl.l2 = L2capLink(handle, addr, hci, log)
                acl.l2.registerServer(L2cap.PSM_SDP) { SdpServer({ records }, log, addr) }
                acl.l2.registerServer(L2cap.PSM_RFCOMM) { ch -> newRfcommMux(acl, ch, false) }
                links[handle] = acl
                byAddr[addr] = acl
                log.log("HCI: ACL link up with $addr (handle 0x%03x, ${if (wasOutgoing) "we dialled" else "phone dialled"})".format(handle))
                if (state == BtDongleState.READY) enterPairing("$addr connected")
                hci.command(Hci.REMOTE_NAME_REQUEST, Bytes.concat(BdAddr.toWire(addr), byteArrayOf(1, 0, 0, 0)))
                if (wasOutgoing) {
                    acl.outboundFlow = true
                    hci.command(Hci.AUTH_REQUESTED, Bytes.putLe16(handle))
                }
            }
            Hci.EV_DISCONNECTION_COMPLETE -> {
                val handle = Bytes.le16(p, 1) and 0x0FFF
                val acl = links.remove(handle) ?: return
                byAddr.remove(acl.addr)
                log.log("HCI: link to ${acl.addr} down, reason ${Hci.statusName(Bytes.u8(p, 3))}")
                acl.l2.closeAll("link down")
                if (links.isEmpty() && !stopped) {
                    setState(BtDongleState.READY, "phone disconnected, discoverable as '${config.localName}'")
                    if (phoneAddress != null) scheduleWake(nextWakeDelay())
                }
            }
            Hci.EV_REMOTE_NAME -> {
                val addr = BdAddr.fromWire(p, 1)
                if (Bytes.u8(p, 0) == 0 && p.size > 7) {
                    val n = String(p, 7, p.size - 7, Charsets.UTF_8).trimEnd('\u0000')
                    names[addr] = n
                    log.log("HCI: $addr is '$n'")
                }
            }
            Hci.EV_AUTH_COMPLETE -> {
                val status = Bytes.u8(p, 0)
                val handle = Bytes.le16(p, 1) and 0x0FFF
                val acl = links[handle]
                log.log("HCI: authentication with ${acl?.addr} ${Hci.statusName(status)}")
                if (acl != null && status == 0) linkSecured(acl.addr)
                if (acl != null && status != 0 && state == BtDongleState.PAIRING && links.size <= 1) setState(BtDongleState.READY, "authentication with ${acl.addr} failed")
                if (acl != null && acl.outboundFlow) {
                    if (status == 0) hci.command(Hci.SET_ENCRYPTION, Bytes.concat(Bytes.putLe16(handle), byteArrayOf(1)))
                    else {
                        log.log("STACK: authentication failed; the stored key may be stale, forgetting nothing but disconnecting. Pair again from the phone.")
                        hci.command(Hci.DISCONNECT, Bytes.concat(Bytes.putLe16(handle), byteArrayOf(0x13)))
                    }
                }
            }
            Hci.EV_ENCRYPTION_CHANGE -> {
                val status = Bytes.u8(p, 0)
                val handle = Bytes.le16(p, 1) and 0x0FFF
                val enc = Bytes.u8(p, 3)
                val acl = links[handle] ?: return
                log.log("HCI: encryption with ${acl.addr} status ${Hci.statusName(status)} enabled=$enc")
                if (status == 0 && enc != 0) linkSecured(acl.addr)
                if (status == 0 && enc != 0 && acl.outboundFlow) onOutboundSecure(acl)
            }
            Hci.EV_LINK_KEY_REQUEST -> {
                val addr = BdAddr.fromWire(p, 0)
                val key = store.get(addr)
                if (key != null) {
                    log.log("HCI: link key request from $addr: have a stored key")
                    hci.command(Hci.LINK_KEY_REPLY, Bytes.concat(BdAddr.toWire(addr), key))
                } else {
                    log.log("HCI: link key request from $addr: none stored, this will be a fresh pairing")
                    hci.command(Hci.LINK_KEY_NEG_REPLY, BdAddr.toWire(addr))
                }
            }
            Hci.EV_LINK_KEY_NOTIFICATION -> {
                val addr = BdAddr.fromWire(p, 0)
                val key = p.copyOfRange(6, 22)
                val type = Bytes.u8(p, 22)
                store.put(addr, key, type)
                log.log("PAIRING: bonded with $addr (${names[addr] ?: "unnamed"}), link key type $type saved")
                setState(BtDongleState.PHONE_CONNECTED, "paired with ${names[addr] ?: addr}")
            }
            Hci.EV_PIN_REQUEST -> {
                val addr = BdAddr.fromWire(p, 0)
                log.log("PAIRING: $addr asked for a legacy PIN; this stack is secure-simple-pairing only, refusing")
                hci.command(Hci.PIN_NEG_REPLY, BdAddr.toWire(addr))
            }
            Hci.EV_IO_CAP_REQUEST -> {
                val addr = BdAddr.fromWire(p, 0)
                log.log("PAIRING: $addr wants our IO capability, answering DisplayYesNo=${config.ioCapability}")
                hci.command(Hci.IO_CAP_REPLY, Bytes.concat(BdAddr.toWire(addr), byteArrayOf(config.ioCapability.toByte(), 0, config.authRequirements.toByte())))
            }
            Hci.EV_IO_CAP_RESPONSE -> {
                log.log("PAIRING: ${BdAddr.fromWire(p, 0)} IO capability ${Bytes.u8(p, 6)}, OOB ${Bytes.u8(p, 7)}, auth ${Bytes.u8(p, 8)}")
            }
            Hci.EV_USER_CONFIRM_REQUEST -> {
                val addr = BdAddr.fromWire(p, 0)
                val value = Bytes.le16(p, 6) or (Bytes.le16(p, 8) shl 16)
                log.log("PAIRING: numeric comparison with $addr, code %06d: confirming automatically (compare it with the phone's)".format(value))
                hci.command(Hci.USER_CONFIRM_REPLY, BdAddr.toWire(addr))
            }
            Hci.EV_SIMPLE_PAIRING_COMPLETE -> {
                log.log("PAIRING: simple pairing with ${BdAddr.fromWire(p, 1)} ${Hci.statusName(Bytes.u8(p, 0))}")
            }
            Hci.EV_INQUIRY_RESULT_RSSI, Hci.EV_INQUIRY_RESULT -> {
                val n = Bytes.u8(p, 0)
                val stride = if (code == Hci.EV_INQUIRY_RESULT) 14 else 14
                for (i in 0 until n) {
                    val o = 1 + i * stride
                    if (o + 9 > p.size) break
                    val addr = BdAddr.fromWire(p, o)
                    val cod = Bytes.u8(p, o + 9) or (Bytes.u8(p, o + 10) shl 8) or (Bytes.u8(p, o + 11) shl 16)
                    inquirySink?.invoke(addr, cod, null)
                }
            }
            Hci.EV_EXT_INQUIRY_RESULT -> {
                if (p.size >= 16) {
                    val addr = BdAddr.fromWire(p, 1)
                    val cod = Bytes.u8(p, 9) or (Bytes.u8(p, 10) shl 8) or (Bytes.u8(p, 11) shl 16)
                    var name: String? = null
                    var o = 15
                    while (o + 1 < p.size) {
                        val l = Bytes.u8(p, o); if (l == 0) break
                        val t = Bytes.u8(p, o + 1)
                        if ((t == 0x08 || t == 0x09) && o + 1 + l <= p.size) name = String(p, o + 2, l - 1, Charsets.UTF_8)
                        o += l + 1
                    }
                    inquirySink?.invoke(addr, cod, name)
                }
            }
            Hci.EV_INQUIRY_COMPLETE -> log.log("HCI: inquiry complete")
            0x12, 0x1B, 0x30, 0x38 -> log.log("HCI: event 0x%02x (role/max-slots/page-repetition/supervision), informational".format(code))
            else -> log.log("HCI: event 0x%02x ignored (${Bytes.hex(p, 0, minOf(p.size, 24))})".format(code))
        }
    }

    // ------------------------------------------------------------------ L2CAP / RFCOMM wiring

    private fun onL2cap(handle: Int, cid: Int, payload: ByteArray) {
        val acl = links[handle]
        if (acl == null) { log.log("L2CAP: data for unknown handle 0x%03x".format(handle)); return }
        acl.l2.onPdu(cid, payload)
    }

    private fun newRfcommMux(acl: Acl, ch: L2capChannel, initiator: Boolean): RfcommMux {
        val services = HashMap<Int, RfcommServer>()
        services[config.aaChannel] = object : RfcommServer {
            override fun onChannel(ch: RfcommChannel) {
                log.log("STACK: ${acl.addr} connected to the Android Auto RFCOMM channel")
                wakeJob?.cancel(); wakeBackoff.reset()
                phoneAddress = acl.addr; store.setLastPeer(acl.addr)
                setState(BtDongleState.AA_CONNECTED, "Android Auto channel open")
                listener.onAaChannel(ch, acl.addr)
                if (config.effectiveWakeMode == WakeMode.HFP_UNTIL_AA) {
                    if (config.dropHfpAt == DropHfpAt.AA_CHANNEL) dropHfp(acl, "the phone opened the Android Auto channel")
                    ch.onClosedInternal = { reofferHfp(acl) }
                }
            }
        }
        services[config.sppChannel] = object : RfcommServer {
            override fun onChannel(ch: RfcommChannel) {
                log.log("STACK: ${acl.addr} (${names[acl.addr] ?: "unnamed"}) opened the serial debug console")
                listener.onSerialChannel(ch, acl.addr)
            }
        }
        if (config.effectiveAdvertiseHfp) services[config.hfpChannel] = object : RfcommServer {
            override fun onChannel(ch: RfcommChannel) = startHfpOn(acl, ch)
        }
        val mux = RfcommMux(acl.addr, ch, exec, services, log)
        mux.initiator = initiator
        mux.onGone = { if (acl.mux === mux) acl.mux = null }
        acl.mux = mux
        return mux
    }

    private fun startHfpOn(acl: Acl, ch: RfcommChannel) {
        if (isPhone(acl.addr) || acl.addr == phoneAddress) { phoneAddress = acl.addr; store.setLastPeer(acl.addr) }
        else log.log("STACK: ${acl.addr} is not a phone (class 0x%06x); not remembering it as the phone to dial".format(peerCod[acl.addr] ?: 0))
        log.log("STACK: hands-free channel to ${acl.addr} is open, starting HFP")
        acl.hfpCh = ch
        ch.onClosedInternal = { if (acl.hfpCh === ch) acl.hfpCh = null }
        val hf = HfpHandsFree(ch, log) {
            setState(BtDongleState.PHONE_CONNECTED, "hands-free link up with ${names[acl.addr] ?: acl.addr}")
        }
        acl.hfp = hf
        hf.start()
    }

    // ------------------------------------------------------------------ dialling the phone

    /** 10 s, 20 s, 40 s ... capped at 5 min; reset by any phone-initiated connection or the AA channel opening. */
    private fun nextWakeDelay(): Long = wakeBackoff.next().also { log.log("STACK: next wake attempt in ${it / 1000}s (attempt ${wakeBackoff.attempts})") }

    /** The phone reached us on its own, so it is near: the schedule starts over. */
    private fun phoneIsNear(why: String) {
        if (wakeBackoff.attempts > 0) log.log("STACK: $why; wake backoff reset")
        wakeBackoff.reset(); wakeThrottleLogged = false
    }

    private fun scheduleWake(delayMs: Long) {
        wakeJob?.cancel()
        if (stopped) return
        wakeJob = exec.postDelayed(delayMs) { wakeNow() }
    }

    /** Dials the last bonded phone (or [addr]) and opens the hands-free link. Safe from any thread. */
    override fun wakePhone(addr: String?) { exec.post {
        if (addr != null) {
            // Named by the caller (user, harness): do it now and start the schedule over.
            phoneAddress = addr
            wakeBackoff.reset()
        } else {
            // The app's automatic poke asks repeatedly: honour it no faster than the backoff schedule.
            val wait = lastWakeAt + wakeBackoff.current() - System.currentTimeMillis()
            if (lastWakeAt != 0L && wait > 0) {
                if (!wakeThrottleLogged) { wakeThrottleLogged = true; log.log("STACK: wake request held back, the phone was dialled recently (backoff ${wakeBackoff.current() / 1000}s, ${wait / 1000}s left)") }
                return@post
            }
        }
        wakeNow()
    } }

    fun wakePhone() = wakePhone(null)

    private fun wakeNow() {
        val addr = phoneAddress ?: return
        if (stopped || state == BtDongleState.AA_CONNECTED) return
        if (config.effectiveWakeMode == WakeMode.NONE) return
        val existing = byAddr[addr]
        if (existing != null) {
            if (existing.outboundFlow) return
            if (existing.hfp?.established == true || existing.hfpStarted) return
            log.log("STACK: phone $addr already connected; opening hands-free toward it")
            existing.outboundFlow = true
            hci.command(Hci.AUTH_REQUESTED, Bytes.putLe16(existing.handle))
            return
        }
        if (!pendingOutgoing.add(addr)) return
        lastWakeAt = System.currentTimeMillis(); wakeThrottleLogged = false
        log.log("STACK: dialling phone $addr (attempt ${wakeBackoff.attempts + 1}, ${config.effectiveWakeMode})")
        hci.command(
            Hci.CREATE_CONNECTION,
            Bytes.concat(BdAddr.toWire(addr), Bytes.putLe16(0xCC18), byteArrayOf(1, 0), Bytes.putLe16(0), byteArrayOf(1))
        ) { status, _ ->
            if (status != 0) {
                pendingOutgoing.remove(addr)
                log.log("HCI: could not start dialling $addr: ${Hci.statusName(status)}")
                scheduleWake(nextWakeDelay())
            }
        }
    }

    private fun onOutboundSecure(acl: Acl) {
        if (acl.hfpStarted) return
        acl.hfpStarted = true
        if (config.effectiveWakeMode == WakeMode.ACL_ONLY) {
            log.log("STACK: link to ${acl.addr} is encrypted; ACL-only wake, opening no profile (calls stay on the unit's own Bluetooth)")
            holdAclOpen(acl)
            return
        }
        log.log("STACK: link to ${acl.addr} is encrypted; asking its SDP for the hands-free gateway")
        val sdp = acl.l2
        sdp.connect(L2cap.PSM_SDP, SdpRfcommQuery(SdpRecords.let { Sdp.uuid16(it.HFP_AG) }, log, acl.addr) { channels ->
            val ch = channels?.firstOrNull()
            if (ch == null) {
                log.log("STACK: ${acl.addr} offers no hands-free gateway; nothing to connect")
                return@SdpRfcommQuery
            }
            val mux0 = acl.mux
            if (mux0 != null) {
                // The phone already has a multiplexer open to us: open our channel inside it.
                mux0.openChannel(ch) { rc -> if (rc != null) startHfpOn(acl, rc) }
                return@SdpRfcommQuery
            }
            sdp.connect(L2cap.PSM_RFCOMM, object : L2capUser {
                var mux: RfcommMux? = null
                override fun onOpen(c: L2capChannel) {
                    val m = newRfcommMux(acl, c, true)
                    mux = m
                    c.user = m
                    m.onOpen(c)
                    m.openChannel(ch) { rc -> if (rc != null) startHfpOn(acl, rc) else log.log("STACK: hands-free channel refused by phone") }
                }
                override fun onData(c: L2capChannel, data: ByteArray) { mux?.onData(c, data) }
                override fun onClosed(c: L2capChannel, reason: String) { mux?.onClosed(c, reason) }
            })
        })
    }

    /** HFP_UNTIL_AA: closes the hands-free DLC only; the multiplexer, link and AA channel stay. */
    private fun dropHfp(acl: Acl, why: String) {
        val c = acl.hfpCh ?: return
        log.log("STACK: $why; closing the hands-free channel to ${acl.addr} so calls are not routed here")
        acl.hfpCh = null
        c.close()
    }

    override fun releaseHfp(reason: String) { exec.post { links.values.toList().forEach { dropHfp(it, reason) } } }

    /** The AA channel closed but the link is still up: offer hands-free again so the phone can start AA once more. */
    private fun reofferHfp(acl: Acl) {
        if (stopped || links[acl.handle] !== acl || acl.hfpCh != null) return
        log.log("STACK: Android Auto channel to ${acl.addr} closed, link still up; offering hands-free again")
        acl.hfpStarted = false
        exec.postDelayed(1000) { if (!stopped && links[acl.handle] === acl && acl.hfpCh == null) onOutboundSecure(acl) }
    }

    /**
     * ACL-only wake: the phone must keep seeing a connected bonded device, and an ACL link with no L2CAP channel is
     * dropped quickly. Hold an RFCOMM multiplexer (no data channel, so no profile) open on it.
     */
    private fun holdAclOpen(acl: Acl) {
        if (acl.mux != null) { log.log("STACK: ${acl.addr} already has a multiplexer open; link is held"); return }
        acl.l2.connect(L2cap.PSM_RFCOMM, object : L2capUser {
            var mux: RfcommMux? = null
            override fun onOpen(c: L2capChannel) {
                val m = newRfcommMux(acl, c, true)
                mux = m; c.user = m; m.onOpen(c)
                log.log("STACK: holding the link to ${acl.addr} with an idle RFCOMM multiplexer")
            }
            override fun onData(c: L2capChannel, data: ByteArray) { mux?.onData(c, data) }
            override fun onClosed(c: L2capChannel, reason: String) { mux?.onClosed(c, reason) }
        })
    }

    // ------------------------------------------------------------------ misc (harness)

    /** Starts an HCI inquiry (results via [inquirySink]). */
    fun inquiry(seconds: Int) = exec.post {
        hci.command(Hci.INQUIRY, byteArrayOf(0x33, 0x8B.toByte(), 0x9E.toByte(), (seconds * 100 / 128).coerceIn(1, 0x30).toByte(), 0))
    }
}
