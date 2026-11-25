package com.andrerinas.openheadunit.btstack

/**
 * The stable surface between the app and the Bluetooth stack implementation. Everything in this file
 * (and the other classes listed in the app's BtStackPolicy) is loaded by the app's own class loader;
 * the implementation behind [BtStackFactory] may come from a hot-loaded dex. Rules for this surface:
 * it must never reference an implementation class, and changing it means bumping [BtStackApi.VERSION].
 */
object BtStackApi {
    /** Bump on any incompatible change to the API classes; a hot dex built for another value is ignored. */
    const val VERSION = 2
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
    /** Closes the hands-free channel (that DLC only; the link and the Android Auto channel stay). For [DropHfpAt.WIFI_START]. */
    fun releaseHfp(reason: String)
    fun peerName(addr: String): String?
}

interface BtStackFactory {
    fun create(transport: HciTransport, store: LinkKeyStore, config: BtDongleConfig, log: BtLog, listener: BtDongleListener): BtStack
}

enum class BtDongleState { STARTING, READY, PAIRING, PHONE_CONNECTED, AA_CONNECTED, FAILED, STOPPED }

class BtDongleConfig(
    val localName: String = "Fiorino Auto",
    val aaChannel: Int = 8,
    val hfpChannel: Int = 7,
    /** RFCOMM channel of the Serial Port debug console. */
    val sppChannel: Int = 9,
    /** 0x01 DisplayYesNo: pairs like a real car, the phone shows a 6 digit code which we confirm. */
    val ioCapability: Int = 0x01,
    val authRequirements: Int = 0x05,
    /** Whether to dial the phone at all (false = [WakeMode.NONE]). Kept for older callers. */
    val connectHfp: Boolean = true,
    /**
     * Whether to publish the Hands-Free SDP record and listen on RFCOMM [hfpChannel]. Off means the phone never
     * sees this device as a hands-free/call-audio car kit, so calls stay on whatever else it is paired with
     * (the head unit's own Bluetooth module).
     */
    val advertiseHfp: Boolean = true,
    /** How the phone is woken when it is known but away. */
    val wakeMode: WakeMode = WakeMode.HFP,
    /** For [WakeMode.HFP_UNTIL_AA]: when the hands-free channel is closed again. */
    val dropHfpAt: DropHfpAt = DropHfpAt.AA_CHANNEL,
    /** Overrides the class of device; null picks [defaultClassOfDevice] for [advertiseHfp]. */
    val classOfDeviceOverride: Int? = null,
) {
    /** The class of device written to the controller. */
    /** [WakeMode.HFP_UNTIL_AA] needs the phone to find and use our hands-free record, so it forces it on. */
    val effectiveAdvertiseHfp: Boolean get() = advertiseHfp || effectiveWakeMode == WakeMode.HFP_UNTIL_AA
    val effectiveClassOfDevice: Int get() = classOfDeviceOverride ?: defaultClassOfDevice(effectiveAdvertiseHfp)
    val effectiveWakeMode: WakeMode get() = if (connectHfp) wakeMode else WakeMode.NONE

    companion object {
        /** Audio + rendering + telephony, major Audio/Video (0x04), minor Car audio (0x08). */
        const val COD_CAR_KIT = 0x640420
        /**
         * Same, minus the Telephony service bit (bit 22): still an Audio/Video car-audio device with the Audio and
         * Rendering service bits, but it no longer claims to be a telephony (hands-free) device.
         */
        const val COD_CAR_AUDIO_NO_TELEPHONY = 0x240420
        fun defaultClassOfDevice(advertiseHfp: Boolean) = if (advertiseHfp) COD_CAR_KIT else COD_CAR_AUDIO_NO_TELEPHONY
    }
}

enum class DropHfpAt { AA_CHANNEL, WIFI_START }

enum class WakeMode {
    /** Dial the phone and open the hands-free service level connection. */
    HFP,
    /** Dial the phone, authenticate and encrypt, open no profile: only keep the ACL up. Gearhead ignores this. */
    ACL_ONLY,
    /**
     * Like [HFP], but the hands-free channel is closed again (DISC on its DLCI only; the multiplexer, the ACL link
     * and the Android Auto channel stay) once Android Auto is under way, so calls are never routed here. It is
     * offered again when the Android Auto channel closes while the link is still up.
     */
    HFP_UNTIL_AA,
    /** Never dial. */
    NONE,
}

interface BtDongleListener {
    fun onState(state: BtDongleState, detail: String)
    /** The phone opened the Android Auto RFCOMM channel. The listener owns its streams from here. */
    fun onAaChannel(ch: BtChannel, peer: String)
    /** A paired device (a Mac, say) opened the Serial Port debug channel. Pairing is the only access control. */
    fun onSerialChannel(ch: BtChannel, peer: String) { ch.close() }
}

