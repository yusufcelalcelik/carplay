package com.andrerinas.openheadunit.btstack

/**
 * The hands-free unit side of HFP's service level connection, with no optional features: enough for
 * the phone to treat this device as a connected car kit. Carries no call audio: the controller is
 * never asked for a SCO link and incoming SCO requests are rejected.
 */
class HfpHandsFree(private val ch: RfcommChannel, private val log: BtLog, private val onEstablished: () -> Unit) {
    private enum class Stage { BRSF, CIND_TEST, CIND_READ, CMER, UP }
    private var stage = Stage.BRSF
    private val pending = StringBuilder()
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
        log.log("HFP: <- $line")
        if (line.startsWith("AT", ignoreCase = true)) {
            // The phone speaking as a hands-free unit toward us: keep it satisfied.
            val reply = if (line.startsWith("AT+BRSF", true)) "\r\n+BRSF: 20\r\n\r\nOK\r\n" else "\r\nOK\r\n"
            ch.write(reply.toByteArray())
            return
        }
        val ack = line.equals("OK", true) || line.startsWith("ERROR", true)
        if (!ack) return
        when (stage) {
            Stage.BRSF -> { stage = Stage.CIND_TEST; send("AT+CIND=?") }
            Stage.CIND_TEST -> { stage = Stage.CIND_READ; send("AT+CIND?") }
            Stage.CIND_READ -> { stage = Stage.CMER; send("AT+CMER=3,0,0,1") }
            Stage.CMER -> { stage = Stage.UP; log.log("HFP: service level connection established"); onEstablished() }
            Stage.UP -> {}
        }
    }

    private fun send(cmd: String) { log.log("HFP: -> $cmd"); ch.write("$cmd\r".toByteArray()) }
}
