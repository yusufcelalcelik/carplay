package com.andrerinas.openheadunit.fiorino

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.os.Build
import android.os.UserManager
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.UsbBtDongleManager
import com.andrerinas.openheadunit.utils.AppLog
import com.yusufcelik.carplaylab.CarPlaySessionService
import com.yusufcelik.carplaylab.CarPlayWiredPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Wired CarPlay: an iPhone plugged into the head unit's USB port. The USB attach handler
 * ([com.andrerinas.openheadunit.app.UsbAttachedActivity]) lands here; the engine's own WIRED path does the rest.
 */
object WiredCarPlayLauncher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var launching = false

    /** Called once from [com.andrerinas.openheadunit.App.onCreate]: keeps the log and the USB Bluetooth dongle in step with a wired session. */
    fun install(app: Context) {
        CarPlaySessionService.wiredListener = { running ->
            if (running) UsbBtDongleManager.yieldTo("wired CarPlay")
            else {
                AppLog.i("CarPlay wired: session over, giving the receiver back")
                UsbBtDongleManager.resumeAfterYield(app)
            }
        }
        // Speed volume for CarPlay, wired and wireless alike, the same way Android Auto gets it.
        CarPlaySessionService.runningListener = { running ->
            if (running) SpeedVolumeOwners.acquire(app, SpeedVolumeOwners.CARPLAY)
            else SpeedVolumeOwners.release(app, SpeedVolumeOwners.CARPLAY)
        }
        // A killed process cannot restore the projection choice a wired session replaced.
        if (Build.VERSION.SDK_INT >= 24 && isUnlocked(app)) CarPlaySessionService.restoreProtocol(app)
    }

    private fun isUnlocked(context: Context) =
        Build.VERSION.SDK_INT < 24 || context.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    private fun interfaceClasses(device: UsbDevice): List<Int> =
        (0 until device.interfaceCount).map { device.getInterface(it).interfaceClass }

    /** True when this attach was an iPhone and has been dealt with here; the caller must not treat it as Android. */
    fun onAttach(context: Context, device: UsbDevice): Boolean {
        val app = context.applicationContext
        if (!CarPlayWiredPolicy.isIphone(device.vendorId, device.productId)) return false
        AppLog.i("CarPlay wired: Apple USB device attached vid=0x%04x pid=0x%04x interfaces=%s"
            .format(device.vendorId, device.productId, interfaceClasses(device)))
        if (!isUnlocked(app)) {
            AppLog.i("CarPlay wired: user not unlocked yet, leaving the iPhone for the next attach")
            return true
        }
        val route = CarPlayWiredPolicy.route(
            device.vendorId, device.productId, CarPlayWiredPolicy.autoOnUsb(app), Build.VERSION.SDK_INT,
            CarPlaySessionService.isWiredRunning() || launching, interfaceClasses(device),
        )
        AppLog.i("CarPlay wired: attach decision = $route")
        when (route) {
            CarPlayWiredPolicy.Route.START -> start(app)
            // A session that is waiting to retry or about to end after a drop reconnects now instead.
            CarPlayWiredPolicy.Route.ALREADY_RUNNING -> CarPlaySessionService.onWiredAttach()
            else -> Unit
        }
        return true
    }

    private fun start(app: Context) {
        launching = true
        scope.launch {
            try {
                AppLog.i("CarPlay wired: stopping Android Auto and other CarPlay sessions first")
                if (!ProjectionPhonePicker.releaseCarPlay(app)) {
                    AppLog.e("CarPlay wired: the previous CarPlay/bridge session did not close; not starting")
                    return@launch
                }
                AapService.instance?.prepareForCarPlay()
                withContext(Dispatchers.IO) { App.provide(app).commManager.disconnectForLinkLoss(3000) }
                AppLog.i("CarPlay wired: starting the CarPlay session service")
                if (!CarPlaySessionService.startWired(app)) return@launch
                runCatching {
                    app.startActivity(Intent().setClassName(app, "com.yusufcelik.carplaylab.CarPlayReceiverActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("wiredUsb", true))
                }.onFailure { AppLog.w("CarPlay wired: could not open the CarPlay screen: ${it.message}") }
            } catch (e: Exception) {
                AppLog.e("CarPlay wired: start failed", e)
            } finally { launching = false }
        }
    }
}
