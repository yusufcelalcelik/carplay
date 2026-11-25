package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.usbdongle

import com.andrerinas.openheadunit.btstack.BtChannel
import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.UsbBtDongleManager
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.ExternalModuleCarrier
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.HandshakeLink
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.OutputStream

/** The phone's Android Auto RFCOMM channel on our USB dongle, as the handshake's byte streams. */
class UsbDongleHandshakeLink(
    private val channel: BtChannel,
    override val peerAddress: String?,
    override val peerName: String?,
) : HandshakeLink {
    init { channel.timeoutMs = 0 } // block like a Bluetooth socket; close() ends the read

    override val input: InputStream get() = channel.input
    override val output: OutputStream get() = channel.output
    override val radioLabel: String? = "USB Bluetooth dongle"
    /** android.bluetooth cannot reach this pairing, so the address must not feed the auto-start wake path. */
    override val persistPeerForAutoStart: Boolean = false
    /** The phone dialled the channel itself, so it is there. */
    override val peerReportedPresent: Boolean = true
    override val retransmitsWhileSilent: Boolean = false
    /** Our own stack writes straight to the controller: no stack race to wait out, and the phone answers in ~200 ms. */
    override val settleDelayMs: Long = 0L
    override val openedAtElapsedMs: Long? get() = UsbBtDongleManager.aaChannelOpenedAt

    override fun close() = channel.close()
}

/**
 * Serves each Android Auto channel the phone opens on the dongle through the existing handshake.
 * The dongle stack itself is owned by [UsbBtDongleManager]; this only bridges its channels into
 * the Native AA manager and forwards the wake request (dial the phone's hands-free profile).
 */
class UsbDongleCarrier(
    private val serve: suspend (HandshakeLink) -> Unit,
    private val isRunning: () -> Boolean,
    private val mayServeHandshake: () -> Boolean,
    private val onPhoneEvidence: () -> Unit,
) : ExternalModuleCarrier {

    private class Arrival(val channel: BtChannel, val peer: String, val name: String?)

    private val arrivals = Channel<Arrival>(Channel.UNLIMITED)
    @Volatile private var stopped = false
    /** The sink this carrier registered, so only it is ever unregistered (a newer carrier's must survive). */
    private val sink: (BtChannel, String, String?) -> Unit = { ch, peer, name ->
        if (arrivals.trySend(Arrival(ch, peer, name)).isFailure) {
            // This carrier is closed: do not leave the phone's channel dangling.
            AppLog.w("NativeAA: [USB-BT] channel from $peer arrived at a closed carrier; closing it")
            ch.close()
        }
    }

    override val sendsWake: Boolean get() = true
    override val rearmsWithoutAndroidRadio: Boolean get() = true

    override fun requestWake(userAsked: Boolean) {
        AppLog.i("NativeAA: [USB-BT] wake requested${if (userAsked) " (WiFi button)" else ""}: dialling the phone's hands-free profile")
        UsbBtDongleManager.wake(force = userAsked)
    }

    suspend fun run() {
        UsbBtDongleManager.setAaSink(sink)
        AppLog.i("NativeAA: [USB-BT] carrier started; waiting for the phone to open the Android Auto channel")
        try {
            while (!stopped && isRunning() && currentCoroutineContext().isActive) {
                val a = withTimeoutOrNull(1_000) { arrivals.receive() } ?: continue
                if (a.channel.closed) {
                    AppLog.i("NativeAA: [USB-BT] the channel from ${a.peer} closed while queued; skipping it")
                    continue
                }
                if (!mayServeHandshake()) {
                    AppLog.w("NativeAA: [USB-BT] handshake backed off; dropping the channel from ${a.peer}")
                    a.channel.close()
                    continue
                }
                onPhoneEvidence()
                AppLog.i("NativeAA: [USB-BT] serving handshake for ${a.name ?: a.peer}")
                try {
                    serve(UsbDongleHandshakeLink(a.channel, a.peer, a.name))
                } catch (e: CancellationException) {
                    if (stopped) throw e
                    AppLog.i("NativeAA: [USB-BT] handshake cancelled; carrier keeps waiting.")
                } catch (e: Exception) {
                    AppLog.w("NativeAA: [USB-BT] handshake ended with ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    a.channel.close()
                }
            }
        } finally {
            UsbBtDongleManager.clearAaSink(sink)
            // Anything still queued belongs to nobody now.
            while (true) { val left = arrivals.tryReceive().getOrNull() ?: break; left.channel.close() }
            AppLog.i("NativeAA: [USB-BT] carrier stopped")
        }
    }

    override fun close() {
        stopped = true
        // Unregister now rather than when run() unwinds: a new carrier may already be arming.
        UsbBtDongleManager.clearAaSink(sink)
        arrivals.close()
    }
}
