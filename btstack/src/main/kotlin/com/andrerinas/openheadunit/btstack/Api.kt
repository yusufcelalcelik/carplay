package com.andrerinas.openheadunit.btstack

/**
 * The stable surface between the app and the Bluetooth stack implementation. Everything in this file
 * (and the other classes listed in the app's BtStackPolicy) is loaded by the app's own class loader;
 * the implementation behind [BtStackFactory] may come from a hot-loaded dex. Rules for this surface:
 * it must never reference an implementation class, and changing it means bumping [BtStackApi.VERSION].
 */
object BtStackApi {
    /** Bump on any incompatible change to the API classes; a hot dex built for another value is ignored. */
    const val VERSION = 1
    /** Class the app loads (reflectively, no-arg constructor) from a hot dex. */
    const val FACTORY_CLASS = "com.andrerinas.openheadunit.btstack.impl.DefaultBtStackFactory"
}

/** One RFCOMM data link as a pair of byte streams. The implementation class is [RfcommChannel]. */
interface BtChannel {
    val serverChannel: Int
    val peer: String
    val closed: Boolean
    var onData: ((ByteArray) -> Unit)?
    var onClose: (() -> Unit)?
    /** Read timeout of [input]; 0 or less blocks until data or close. */
    var timeoutMs: Long
    val input: java.io.InputStream
    val output: java.io.OutputStream
    fun write(data: ByteArray)
    fun close()
}

/** Exactly what the app asks of a running stack. */
interface BtStack {
    val state: BtDongleState
    val localAddress: String
    val phoneAddress: String?
    fun start()
    fun stop()
    /** Dials the last bonded phone (or [addr]) and opens the hands-free link. */
    fun wakePhone(addr: String?)
    fun peerName(addr: String): String?
}

interface BtStackFactory {
    fun create(transport: HciTransport, store: LinkKeyStore, config: BtDongleConfig, log: BtLog, listener: BtDongleListener): BtStack
}

enum class BtDongleState { STARTING, READY, PAIRING, PHONE_CONNECTED, AA_CONNECTED, FAILED, STOPPED }

class BtDongleConfig(
    val localName: String = "Fiorino Auto",
    /** Audio + rendering + telephony service classes, major Audio/Video, minor Car audio. */
    val classOfDevice: Int = 0x640420,
    val aaChannel: Int = 8,
    val hfpChannel: Int = 7,
    /** RFCOMM channel of the Serial Port debug console. */
    val sppChannel: Int = 9,
    /** 0x01 DisplayYesNo: pairs like a real car, the phone shows a 6 digit code which we confirm. */
    val ioCapability: Int = 0x01,
    val authRequirements: Int = 0x05,
    /** Whether to open the hands-free link toward the phone (what makes Android Auto start). */
    val connectHfp: Boolean = true,
)

interface BtDongleListener {
    fun onState(state: BtDongleState, detail: String)
    /** The phone opened the Android Auto RFCOMM channel. The listener owns its streams from here. */
    fun onAaChannel(ch: BtChannel, peer: String)
    /** A paired device (a Mac, say) opened the Serial Port debug channel. Pairing is the only access control. */
    fun onSerialChannel(ch: BtChannel, peer: String) { ch.close() }
}

