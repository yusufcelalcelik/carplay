package com.andrerinas.openheadunit.btstack

/**
 * The hands-free unit side of HFP's service level connection, with no optional features: enough for
 * the phone to treat this device as a connected car kit. Carries no call audio: the controller is
 * never asked for a SCO link and incoming SCO requests are rejected.
 *
 * Feature bitmaps are zero in both directions (AT+BRSF=0 from us, +BRSF: 0 from [answer]) so the phone
 * has no reason to route a call, voice recognition or in-band ring to this device.
 *
 * Also copes with a peer that speaks the gateway side to us (it sends AT commands): see [answer].
 */
class HfpHandsFree(private val ch: BtChannel, private val log: BtLog, private val onEstablished: () -> Unit) {
    private enum class Stage { BRSF, CIND_TEST, CIND_READ, CMER, UP }
    private var stage = Stage.BRSF
    private val pending = StringBuilder()
    private var unsolicited = 0
    val established: Boolean get() = stage == Stage.UP

    fun start() {
        ch.onData = { onBytes(it) }
        log.log("HFP: opening service level connection (AT+BRSF=0)")
        ch.write("AT+BRSF=0\r".toByteArray())
    }

    private fun onBytes(b: ByteArray) {
        pending.append(String(b, Charsets.ISO_8859_1))
        val lines = pending.toString().split('\r', '\n')
        pending.setLength(0)
        pending.append(lines.last())
        for (line in lines.dropLast(1).map { it.trim() }.filter { it.isNotEmpty() }) onLine(line)
    }

    private fun onLine(line: String) {
        if (line.startsWith("AT", ignoreCase = true)) {
            log.log("HFP: <- $line")
            // The peer speaking as a hands-free unit toward us: answer the SLC sequence.
            ch.write(answer(line).toByteArray())
            return
        }
        val ok = line.equals("OK", true)
        val err = line.startsWith("ERROR", true) || line.startsWith("+CME ERROR", true)
        if (!ok && !err) {
            // +BRSF / +CIND data lines and unsolicited results (+CIEV, +BSIR, RING, +CLIP, +VGS ...): nothing to answer.
            if (stage != Stage.UP || ++unsolicited <= 10) log.log("HFP: <- $line")
            return
        }
        log.log("HFP: <- $line")
        if (err) log.log("HFP: the phone refused a step of the service level connection in stage $stage; carrying on")
        when (stage) {
            Stage.BRSF -> { stage = Stage.CIND_TEST; send("AT+CIND=?") }
            Stage.CIND_TEST -> { stage = Stage.CIND_READ; send("AT+CIND?") }
            Stage.CIND_READ -> { stage = Stage.CMER; send("AT+CMER=3,0,0,1") }
            Stage.CMER -> { stage = Stage.UP; log.log("HFP: service level connection established"); onEstablished() }
            Stage.UP -> {}
        }
    }

    private fun send(cmd: String) { log.log("HFP: -> $cmd"); ch.write("$cmd\r".toByteArray()) }

    companion object {
        private fun ok(vararg info: String) = info.joinToString("") { "\r\n$it\r\n" } + "\r\nOK\r\n"

        /** Indicators reported by AT+CIND=?, in order: service, call, callsetup, callheld, signal, roam, battchg. */
        const val CIND_TEST = "+CIND: (\"service\",(0,1)),(\"call\",(0,1)),(\"callsetup\",(0-3)),(\"callheld\",(0-2)),(\"signal\",(0-5)),(\"roam\",(0,1)),(\"battchg\",(0-5))"

        /**
         * The reply to one AT command from a peer acting as hands-free unit, as the bytes to write.
         * The standard SLC commands get their proper answers (no features, no calls); other well-formed
         * commands that need no state are acknowledged; anything unknown gets ERROR.
         */
        fun answer(line: String): String {
            val cmd = line.trim().uppercase()
            return when {
                cmd.startsWith("AT+BRSF") -> ok("+BRSF: 0")
                cmd == "AT+CIND=?" -> ok(CIND_TEST)
                cmd == "AT+CIND?" -> ok("+CIND: 0,0,0,0,0,0,0")
                cmd.startsWith("AT+CMER") -> ok()
                cmd == "AT+CHLD=?" -> ok("+CHLD: (0)")
                cmd == "AT+CLCC" || cmd == "AT+CNUM" -> ok()
                cmd == "AT+COPS?" -> ok("+COPS: 0,0,\"\"")
                cmd.startsWith("AT+COPS") || cmd.startsWith("AT+CLIP") || cmd.startsWith("AT+CCWA") ||
                    cmd.startsWith("AT+CMEE") || cmd.startsWith("AT+NREC") || cmd.startsWith("AT+VGS") ||
                    cmd.startsWith("AT+VGM") || cmd.startsWith("AT+BIA") || cmd.startsWith("AT+BIEV") ||
                    cmd.startsWith("AT+XAPL") || cmd.startsWith("AT+IPHONEACCEV") || cmd == "AT" -> ok()
                cmd == "AT+BIND=?" -> ok("+BIND: ()")
                cmd == "AT+BIND?" -> ok()
                else -> "\r\nERROR\r\n"
            }
        }
    }
}
