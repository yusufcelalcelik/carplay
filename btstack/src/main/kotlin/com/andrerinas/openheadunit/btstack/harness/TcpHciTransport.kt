package com.andrerinas.openheadunit.btstack.harness

import com.andrerinas.openheadunit.btstack.HciTransport
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.Socket

/** H4-framed HCI over a local TCP socket; the other end is tools/btdongle/hci_bridge.py driving the dongle through libusb. */
class TcpHciTransport(private val host: String, private val port: Int) : HciTransport {
    private var socket: Socket? = null
    private var out: OutputStream? = null
    @Volatile private var closed = false

    override fun start(listener: HciTransport.Listener) {
        val s = Socket(host, port)
        s.tcpNoDelay = true
        socket = s
        out = s.getOutputStream()
        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        Thread({
            try {
                while (!closed) {
                    when (val t = input.readUnsignedByte()) {
                        4 -> {
                            val code = input.readUnsignedByte(); val len = input.readUnsignedByte()
                            val body = ByteArray(len); input.readFully(body)
                            listener.onEvent(byteArrayOf(code.toByte(), len.toByte()) + body)
                        }
                        2 -> {
                            val hdr = ByteArray(4); input.readFully(hdr)
                            val len = (hdr[2].toInt() and 0xFF) or ((hdr[3].toInt() and 0xFF) shl 8)
                            val body = ByteArray(len); input.readFully(body)
                            listener.onAcl(hdr + body)
                        }
                        else -> System.err.println("bridge sent unexpected packet type $t")
                    }
                }
            } catch (e: Exception) {
                if (!closed) listener.onClosed(e.toString())
            }
        }, "tcp-hci-reader").also { it.isDaemon = true }.start()
    }

    @Synchronized private fun write(type: Int, packet: ByteArray) {
        val o = out ?: return
        o.write(byteArrayOf(type.toByte()) + packet)
        o.flush()
    }

    override fun sendCommand(packet: ByteArray) = write(1, packet)
    override fun sendAcl(packet: ByteArray) = write(2, packet)

    override fun close() {
        closed = true
        try { socket?.close() } catch (_: Exception) {}
    }
}
