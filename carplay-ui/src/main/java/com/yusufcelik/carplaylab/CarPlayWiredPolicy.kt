package com.yusufcelik.carplaylab

import android.content.Context
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.transport.IphoneUsbMatcher

/** Decides what a USB attach means for wired CarPlay, and owns the one user setting. */
object CarPlayWiredPolicy {
    const val PREFS = "carplay-lab"
    const val KEY_AUTO_ON_USB = "wired-usb-auto"
    const val KEY_PREVIOUS_PROTOCOL = "wired-prev-protocol"

    enum class Route { NOT_IPHONE, UNSUPPORTED_OS, DISABLED, ALREADY_RUNNING, START }

    /** The engine's own Apple-vendor matcher, so the app and the engine can never disagree about what an iPhone is. */
    fun isIphone(vendorId: Int, productId: Int): Boolean =
        IphoneUsbMatcher.appleVendor().matches(vendorId, productId)

    private const val CLASS_PTP = 6
    private const val CLASS_VENDOR = 255

    /**
     * Apple makes more USB gear than phones (ethernet adapters, keyboards). A phone always shows a PTP or a
     * vendor interface; a device that lists interfaces and has neither is not one. No interfaces listed means unknown.
     */
    fun looksLikePhone(interfaceClasses: Collection<Int>): Boolean =
        interfaceClasses.isEmpty() || interfaceClasses.any { it == CLASS_PTP || it == CLASS_VENDOR }

    fun route(
        vendorId: Int, productId: Int, autoOnUsb: Boolean, sdkInt: Int, wiredSessionRunning: Boolean,
        interfaceClasses: Collection<Int> = emptyList(),
    ): Route = when {
        !isIphone(vendorId, productId) || !looksLikePhone(interfaceClasses) -> Route.NOT_IPHONE
        sdkInt < 24 -> Route.UNSUPPORTED_OS
        !autoOnUsb -> Route.DISABLED
        // The iPhone re-enumerates while the engine brings it up; those attaches belong to the live session.
        wiredSessionRunning -> Route.ALREADY_RUNNING
        else -> Route.START
    }

    /** What a wired session does after its link drops: bring CarPlay up again on the same cable, or end until the next plug-in. */
    enum class Recovery { RETRY, GIVE_UP }

    /** Lost links in a row (no video frame in between) after which the session stops trying until the cable is plugged in again. */
    const val MAX_RECOVERIES = 8

    /**
     * A drop with the iPhone still on the bus (a USB glitch, the iPhone ending its CarPlay side, a stalled start) is
     * retried on the same cable; an iPhone that is gone was unplugged, and its next attach starts a fresh session.
     */
    fun recovery(iphoneAttached: Boolean, failuresInARow: Int): Recovery =
        if (iphoneAttached && failuresInARow <= MAX_RECOVERIES) Recovery.RETRY else Recovery.GIVE_UP

    /** Wait before checking the bus again after the [failuresInARow]th drop: 1, 2, 4, 8 s, then 15 s. */
    fun recoveryDelayMillis(failuresInARow: Int): Long =
        if (failuresInARow <= 1) 1_000L else minOf(15_000L, 1_000L shl minOf(failuresInARow - 1, 4))

    fun autoOnUsb(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_ON_USB, true)

    fun setAutoOnUsb(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_ON_USB, enabled).apply()
    }

    /** One log line per engine stage of the wired bring-up, in the order the engine reports them. */
    fun describe(status: CarPlayStatus): String? = when (status) {
        CarPlayStatus.DiscoveringIphone -> "wired: iPhone USB'de aranıyor"
        CarPlayStatus.WaitingForIphone -> "wired: iPhone bekleniyor"
        is CarPlayStatus.IphoneNotListed -> "wired: Android iPhone'u listelemiyor (başka USB aygıtı var mı=${status.nonHubDeviceListed})"
        CarPlayStatus.RequestingIphonePermission -> "wired: USB izni isteniyor"
        CarPlayStatus.WaitingForReenumeration -> "wired: iPhone yeniden numaralanıyor (USB attach bekleniyor)"
        CarPlayStatus.SelectingConfiguration -> "wired: USB yapılandırması seçiliyor (usbmux)"
        CarPlayStatus.OpeningDataPaths -> "wired: usbmux/lockdown veri yolları açılıyor"
        CarPlayStatus.Pairing -> "wired: Lockdown eşleştirme (iPhone'da Güven'e dokun)"
        CarPlayStatus.ConnectingControl -> "wired: iAP2 tanıtımı ve MFi doğrulaması"
        CarPlayStatus.AttachingNetwork -> "wired: CarPlay ağı bağlanıyor"
        CarPlayStatus.RunningControl -> "wired: CarPlay oturumu başlatılıyor"
        CarPlayStatus.ControlEnded -> "wired: kontrol oturumu sona erdi"
        CarPlayStatus.DiscoveringMfi, CarPlayStatus.WaitingForMfi, CarPlayStatus.RequestingMfiPermission -> "wired: MFi kimliği hazırlanıyor"
        CarPlayStatus.MfiReady -> "wired: MFi yerel imzalama hazır"
        is CarPlayStatus.Failed -> "wired: HATA ${status.message}"
        else -> null
    }
}
