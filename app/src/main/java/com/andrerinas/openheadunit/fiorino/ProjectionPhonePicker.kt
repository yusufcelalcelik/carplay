package com.andrerinas.openheadunit.fiorino

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.DriverCandidatePolicy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.ExternalBtTransportPolicy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.connection.usb.UsbCableState
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ToastUtils
import com.andrerinas.openheadunit.utils.BluetoothHelper
import com.andrerinas.openheadunit.utils.bluetooth.BluetoothPeerDiscovery
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** A protocol choice belongs to a phone address, never to its display name. */
object ProjectionPhonePicker {
    private fun prefs(context: Context) = context.getSharedPreferences("projection-phones", Context.MODE_PRIVATE)
    fun carPlaySelected(context: Context) = prefs(context).getString("selected-protocol", null) == "CARPLAY"
    fun selectAndroidAuto(context: Context) { prefs(context).edit().putString("selected-protocol", "ANDROID_AUTO").apply() }
    fun autoCarPlayReady(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 24 || !carPlaySelected(context)) return false
        val saved = context.getSharedPreferences("carplay-lab", Context.MODE_PRIVATE)
        return saved.getBoolean("auto-connect", false) && !saved.getBoolean("paused", false) &&
            saved.getString("iphone", null) != null && saved.getString("host-bt-mac", null) != null
    }
    fun openSavedCarPlay(activity: FragmentActivity): Boolean {
        if (!autoCarPlayReady(activity)) return false
        val peer = activity.getSharedPreferences("carplay-lab", Context.MODE_PRIVATE).getString("iphone", null)
        launchCarPlay(activity, peer, false)
        return true
    }
    private var switching = false

    private val shownDialogs = mutableListOf<androidx.appcompat.app.AlertDialog>()
    private var shownExplicit = false

    private fun track(dialog: androidx.appcompat.app.AlertDialog) {
        shownDialogs.removeAll { !it.isShowing }
        shownDialogs += dialog
    }

    /**
     * Closes a chooser that opened by itself when a cable takes over. One the user opened on
     * purpose from settings is left alone: they are in the middle of changing the choice.
     */
    fun dismissForUsb() {
        if (shownExplicit) return
        val open = shownDialogs.filter { it.isShowing }
        shownDialogs.clear()
        if (open.isEmpty()) return
        AppLog.i("ProjectionPhonePicker: USB took over, dismissing the open phone chooser")
        open.forEach { runCatching { it.dismiss() } }
    }

    /**
     * @param explicit the user asked for the list (settings entry, long press, automation switch
     *   command): it shows even with one phone and on a cable. Otherwise [WirelessChooserPolicy] decides.
     */
    fun show(activity: FragmentActivity, explicit: Boolean = false, legacy: (() -> Unit)? = null) {
        if (switching) return
        val usbReason = if (explicit) null else UsbCableState.reason(activity)
        if (usbReason != null) {
            AppLog.i("ProjectionPhonePicker: no wireless phone chooser, cable is active ($usbReason)")
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(activity,
                Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 71)
            message(activity, "Bluetooth iznini verip bağlantı düğmesine tekrar dokun.")
            return
        }
        val snapshot = BluetoothPeerDiscovery.read(activity)
        val devices = snapshot.androidDevices.associateBy { it.address }
        val peers = snapshot.inventory.peers.filter { peer ->
            val device = devices[peer.address] ?: return@filter true
            val result = BluetoothHelper.classifyDevice(device, DriverCandidatePolicy.Pin.NONE)
            result.verdict != DriverCandidatePolicy.Verdict.NOT_A_PHONE || result.reason == DriverCandidatePolicy.Reason.IOS_CARPLAY
        }
        val settings = App.provide(activity).settings
        val remembered = WirelessChooserPolicy.rememberedAmong(
            peers.map { it.address }, settings.nativePreferredDeviceMac, settings.lastConnectedNativeMac)
        val decision = WirelessChooserPolicy.decide(peers.size, remembered != null, usbActive = false, explicitRequest = explicit)
        if (decision == WirelessChooserPolicy.Decision.AUTO_SINGLE || decision == WirelessChooserPolicy.Decision.AUTO_REMEMBERED) {
            val peer = if (decision == WirelessChooserPolicy.Decision.AUTO_SINGLE) peers[0]
                else peers.first { it.address.equals(remembered, ignoreCase = true) }
            val ios = DriverCandidatePolicy.isCarPlayPhone(devices[peer.address]?.uuids?.map { it.uuid.toString() })
            val carPlay = ios || prefs(activity).getString("protocol.${peer.address}", null) == "CARPLAY"
            AppLog.i("ProjectionPhonePicker: phone chooser skipped, $decision: ${peer.name ?: "phone"} (${peer.address}) of ${peers.size} candidate(s), " +
                "protocol=${if (carPlay) "CarPlay" else "Android Auto"}")
            connect(activity, peer.address, carPlay)
            return
        }
        shownExplicit = explicit
        val builder = MaterialAlertDialogBuilder(activity).setTitle("Hangi telefona bağlanmak istiyorsun?")
        val wiredRow = "Kablolu CarPlay (USB) • iPhone'u kabloyla tak"
        builder.setItems((peers.map { peer ->
            val ios = DriverCandidatePolicy.isCarPlayPhone(devices[peer.address]?.uuids?.map { it.uuid.toString() })
            val protocol = if (ios) "CarPlay" else when (prefs(activity).getString("protocol.${peer.address}", null)) {
                "ANDROID_AUTO" -> "Android Auto"; "CARPLAY" -> "CarPlay"; else -> "Telefon türünü seç"
            }
            "${peer.name ?: "Telefon"} • $protocol"
        } + wiredRow).toTypedArray()) { _, index ->
            if (index == peers.size) { com.yusufcelik.carplaylab.CarPlayWiredSettingsDialog.show(activity); return@setItems }
            val peer = peers[index]
            val ios = DriverCandidatePolicy.isCarPlayPhone(devices[peer.address]?.uuids?.map { it.uuid.toString() })
            val stored = prefs(activity).getString("protocol.${peer.address}", null)
            if (ios || stored == "CARPLAY") connect(activity, peer.address, true)
            else if (stored == "ANDROID_AUTO") connect(activity, peer.address, false)
            else MaterialAlertDialogBuilder(activity).setTitle("${peer.name ?: "Telefon"} hangi tür?")
                .setItems(arrayOf("Android • Android Auto", "iPhone • CarPlay")) { _, choice ->
                    connect(activity, peer.address, choice == 1)
                }.show()
        }
        builder.setPositiveButton("Yeni telefon eşleştir") { _, _ ->
            MaterialAlertDialogBuilder(activity).setTitle("Telefon türü")
                .setItems(arrayOf("Android Auto", "iPhone • CarPlay")) { _, choice ->
                    if (choice == 0) {
                        prefs(activity).edit().putString("selected-protocol", "ANDROID_AUTO").apply()
                        activity.startActivity(Intent(activity, BluetoothSetupActivity::class.java))
                    } else launchCarPlay(activity, null, discover = true)
                }.show()
        }.setNegativeButton("Vazgeç", null)
        builder.setNeutralButton("Cihazları yönet") { _, _ -> manageSavedDevices(activity, legacy) }
        track(builder.show())
    }

    fun manageSavedDevices(activity: FragmentActivity, legacy: (() -> Unit)? = null) {
        val options = mutableListOf("Uygulamadaki telefon tercihlerini sıfırla", "Bluetooth eşleşmelerini yönet")
        if (legacy != null) options += "Diğer bağlantı yöntemleri"
        MaterialAlertDialogBuilder(activity).setTitle("Kayıtlı telefonlar")
            .setItems(options.toTypedArray()) { _, choice -> when (choice) {
                0 -> MaterialAlertDialogBuilder(activity).setTitle("Kayıtlı telefonlar unutulsun mu?")
                    .setMessage("Android Auto telefon seçimleri ve CarPlay yetkilendirmeleri silinir, otomatik bağlantı durur. Teybin alıcı adresi, ekran ve ses ayarları korunur. Sistem Bluetooth eşleşmelerini ayrıca Bluetooth ayarlarından kaldırabilirsin.")
                    .setNegativeButton("Vazgeç", null).setPositiveButton("Telefonları unut") { _, _ ->
                        activity.lifecycleScope.launch {
                            AapService.instance?.prepareForCarPlay()
                            if (!releaseCarPlay(activity)) { message(activity, "Oturum kapanmadı; kayıtlar silinmedi."); return@launch }
                            withContext(Dispatchers.IO) { App.provide(activity).commManager.disconnectForLinkLoss(3000) }
                            SavedPhoneState.clear(activity, App.provide(activity).settings)
                            message(activity, "Uygulamanın telefon kayıtları temizlendi. Yeni telefon eşleştirebilirsin.")
                        }
                    }.show()
                1 -> runCatching { activity.startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
                    .onFailure { message(activity, "Teybin fabrika Bluetooth uygulamasını aç.") }
                else -> activity.lifecycleScope.launch {
                    if (releaseCarPlay(activity)) { selectAndroidAuto(activity); legacy?.invoke() }
                }
            } }.setNegativeButton("Kapat", null).show()
    }

    private fun connect(activity: FragmentActivity, mac: String, carPlay: Boolean) {
        if (carPlay && Build.VERSION.SDK_INT < 24) { message(activity, "CarPlay için Android 7.0 veya üzeri gerekli."); return }
        if (!carPlay && NativeAaHandshakeManager.wifiButtonRoute(activity) == ExternalBtTransportPolicy.WifiButton.ANDROID_RADIO &&
            !runCatching { BluetoothHelper.getBluetoothAdapter(activity)?.isEnabled == true }.getOrDefault(false)) {
            activity.startActivity(Intent(activity, BluetoothSetupActivity::class.java)
                .putExtra(BluetoothSetupActivity.EXTRA_NATIVE_PHONE, mac))
            return
        }
        val protocol = if (carPlay) "CARPLAY" else "ANDROID_AUTO"
        prefs(activity).edit().putString("protocol.$mac", protocol).putString("selected-protocol", protocol).apply()
        if (carPlay) launchCarPlay(activity, mac, false)
        else activity.lifecycleScope.launch {
            if (!releaseCarPlay(activity)) { message(activity, "CarPlay kapanıyor; birazdan Android telefonu tekrar seç."); return@launch }
            App.provide(activity).settings.configureNativeReceiver(mac)
            ContextCompat.startForegroundService(activity, Intent(activity, AapService::class.java)
                .setAction(if (App.provide(activity).commManager.isConnected) AapService.ACTION_NATIVE_AA_SWITCH_DEVICE else AapService.ACTION_NATIVE_AA_POKE)
                .putExtra(AapService.EXTRA_MAC, mac).putExtra(AapService.EXTRA_EXPLICIT_PICK, true))
        }
    }
    internal suspend fun releaseCarPlay(context: Context, includeBridge: Boolean = true): Boolean {
        if (includeBridge && com.andrerinas.openheadunit.bridge.UsbBridgeService.running) {
            com.andrerinas.openheadunit.bridge.UsbBridgeService.stop(context)
            val stopped = withTimeoutOrNull(6000) {
                while (com.andrerinas.openheadunit.bridge.UsbBridgeService.running) delay(100)
                true
            } == true
            if (!stopped || !awaitWifiRelease(context)) return false
        }
        if (Build.VERSION.SDK_INT < 24) return true
        com.yusufcelik.carplaylab.CarPlaySessionService.stop(context)
        return withTimeoutOrNull(6000) {
            while (!com.yusufcelik.carplaylab.CarPlaySessionService.isReleased()) delay(100)
            true
        } ?: false
    }

    private fun launchCarPlay(activity: FragmentActivity, mac: String?, discover: Boolean) {
        if (switching) return
        if (Build.VERSION.SDK_INT < 24) { message(activity, "CarPlay için Android 7.0 veya üzeri gerekli."); return }
        val needed = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.NEARBY_WIFI_DEVICES
        val missing = needed.filter { ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            activity.requestPermissions(missing.toTypedArray(), 72)
            message(activity, "Ağ iznini verip CarPlay telefonunu tekrar seç.")
            return
        }
        prefs(activity).edit().putString("selected-protocol", "CARPLAY").apply()
        switching = true
        activity.lifecycleScope.launch {
            try {
                if (com.andrerinas.openheadunit.bridge.UsbBridgeService.running && !releaseCarPlay(activity)) {
                    message(activity, "USB köprüsü kapanmadı; tekrar dene."); return@launch
                }
                val lastIphone = activity.getSharedPreferences("carplay-lab", Context.MODE_PRIVATE).getString("iphone", null)
                if (mac != null && mac != lastIphone && !releaseCarPlay(activity)) {
                    message(activity, "Önceki iPhone bağlantısı kapanıyor; tekrar dene."); return@launch
                }
                // Stop reconnect before touching the old interface. Do not run two receivers on P2P.
                val heldAaWifi = AapService.instance?.prepareForCarPlay() == true
                withContext(Dispatchers.IO) { App.provide(activity).commManager.disconnectForLinkLoss(3000) }
                val ready = if (android.os.Build.VERSION.SDK_INT >= 24 &&
                    com.yusufcelik.carplaylab.CarPlaySessionService.isRunning() || !heldAaWifi) true else awaitWifiRelease(activity)
                if (!ready) { message(activity, "Android Auto ağı kapanmadı. Bağlantıyı durdurup tekrar dene."); return@launch }
                activity.startActivity(Intent().setClassName(activity, "com.yusufcelik.carplaylab.CarPlayReceiverActivity")
                    .putExtra("selectedPhoneMac", mac).putExtra("startReceiver", !discover).putExtra("discover", discover))
            } catch (_: Exception) { message(activity, "CarPlay açılamadı. Bağlantı izinlerini kontrol et.") }
            finally { switching = false }
        }
    }

    private suspend fun awaitWifiRelease(context: Context): Boolean {
        val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return true
        val channel = manager.initialize(context, context.mainLooper, null) ?: return false
        return try {
            withTimeoutOrNull(6000) {
                while (true) {
                    val absent = suspendCancellableCoroutine<Boolean> { continuation ->
                        manager.requestGroupInfo(channel) { group -> if (continuation.isActive) continuation.resume(group == null) }
                    }
                    if (absent) break
                    delay(150)
                }
                true
            } ?: false
        } finally { if (Build.VERSION.SDK_INT >= 27) channel.close() }
    }
    private fun message(context: Context, text: String) = ToastUtils.showToast(context, text, android.widget.Toast.LENGTH_LONG, force = true)
}
