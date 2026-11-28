package com.andrerinas.openheadunit.fiorino

import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.UsbBtDongleManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.os.Bundle
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.widget.*
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.main.settings.SettingItem
import com.andrerinas.openheadunit.utils.AutoDiagnostics
import com.andrerinas.openheadunit.utils.debug.DebugControl
import com.andrerinas.openheadunit.utils.debug.DebugInfo
import com.andrerinas.openheadunit.utils.ToastUtils

/** Small vehicle-specific setup surface. Projection and transports remain in the upstream engine. */
class FiorinoSettingsActivity : VehiclePreferencesActivity() {
    /** Advanced mode lists the expert Fiorino settings; the default is the short everyday page. */
    private val advancedMode get() = intent?.getBooleanExtra(EXTRA_ADVANCED, false) == true
    override val titleResource get() =
        if (advancedMode) R.string.fiorino_title_advanced else R.string.fiorino_title_settings
    private var microphoneTestMessage = "Mikrofon testine hazır."
    @Volatile private var testing = false
    @Volatile private var testRecord: AudioRecord? = null
    private val testGeneration = java.util.concurrent.atomic.AtomicInteger()
    private val diagnosticsListener = AutoDiagnostics.Listener {
        if (!isFinishing && !isDestroyed) updatePreferences()
    }
    private val usbBluetoothListener: () -> Unit = {
        runOnUiThread { if (!isFinishing && !isDestroyed) updatePreferences() }
    }

    private fun diagnosticStatus(state: AutoDiagnostics.State): String = when (state) {
        is AutoDiagnostics.State.Writing ->
            if (state.dump) getString(R.string.fiorino_diag_status_writing, state.progress) else state.progress
        is AutoDiagnostics.State.Done ->
            getString(if (state.dump) R.string.fiorino_diag_status_done else R.string.fiorino_log_status_done, state.folderPath)
        is AutoDiagnostics.State.Failed -> state.message
        is AutoDiagnostics.State.Idle -> getString(
            if (AutoDiagnostics.drivePresent) R.string.fiorino_diag_status_ready else R.string.fiorino_diag_status_no_drive)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updatePreferences()
    }

    override fun onStart() {
        super.onStart()
        AutoDiagnostics.addListener(diagnosticsListener)
        UsbBtDongleManager.addStatusListener(usbBluetoothListener)
    }

    override fun onResume() {
        super.onResume()
        // Back from the overlay permission screen: show the overlay if it was granted meanwhile.
        com.andrerinas.openheadunit.utils.ScreenLogControl.apply(this, settings)
        updatePreferences()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 60 && Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            App.provide(this).commManager.isConnected) {
            startService(com.andrerinas.openheadunit.location.GpsLocationService.intent(this))
        }
    }

    private fun updatePreferences() {
        showPreferences(if (advancedMode) advancedItems() else simpleItems())
    }

    /** The everyday page: only what a driver uses, then one entry to everything else. */
    private fun simpleItems(): List<SettingItem> {
        val items = mutableListOf<SettingItem>()
        var section: SimpleSettingsPolicy.Section? = null
        for (entry in SimpleSettingsPolicy.entries(DIAGNOSTIC_LOGGING_AVAILABLE, UsbBtDongleManager.present(this))) {
            if (entry.section != section) {
                section = entry.section
                items.add(SettingItem.CategoryHeader("simple-${entry.section.name}", when (entry.section) {
                    SimpleSettingsPolicy.Section.CONNECTION -> R.string.fiorino_connection_category
                    SimpleSettingsPolicy.Section.SOUND -> R.string.fiorino_simple_sound_category
                    SimpleSettingsPolicy.Section.DISPLAY -> R.string.fiorino_simple_display_category
                    SimpleSettingsPolicy.Section.DIAGNOSTICS -> R.string.fiorino_diagnostics
                    SimpleSettingsPolicy.Section.MORE -> R.string.fiorino_simple_more_category
                }))
            }
            simpleItem(entry.id, items)
        }
        return items
    }

    private fun simpleItem(id: String, items: MutableList<SettingItem>) {
        when (id) {
            SimpleSettingsPolicy.WIRELESS_METHOD -> {
                val wirelessMethod = WirelessMethodPolicy.current(settings.wifiConnectionMode)
                items.add(SettingItem.SettingEntry(id, R.string.fiorino_wireless_method,
                    getString(when (wirelessMethod) {
                        WirelessMethodPolicy.Method.NATIVE -> R.string.fiorino_wireless_method_native
                        WirelessMethodPolicy.Method.HEADUNIT_SERVER -> R.string.fiorino_wireless_method_server
                        WirelessMethodPolicy.Method.OTHER -> R.string.fiorino_wireless_method_other
                    }), descriptionResId = R.string.fiorino_simple_wireless_method_hint) { pickWirelessMethod() })
                if (wirelessMethod == WirelessMethodPolicy.Method.HEADUNIT_SERVER) {
                    items.add(SettingItem.InfoBanner("headunitServerInfo", R.string.fiorino_headunit_server_steps))
                }
            }
            SimpleSettingsPolicy.PROJECTION_PHONE -> items.add(SettingItem.SettingEntry(id,
                R.string.fiorino_simple_pick_phone, "", descriptionResId = R.string.fiorino_simple_pick_phone_hint) {
                ProjectionPhonePicker.show(this, explicit = true)
            })
            SimpleSettingsPolicy.USB_BLUETOOTH -> items.add(SettingItem.ToggleSettingEntry(id,
                R.string.usb_bt_title, null, settings.usbBluetoothDongleEnabled,
                descriptionOverride = UsbBtDongleManager.statusLine(this)) { on ->
                settings.usbBluetoothDongleEnabled = on
                // Re-arm wireless so the route (dongle or the unit's own Bluetooth) is chosen again.
                if (!on) UsbBtDongleManager.stop("switched off in settings")
                com.andrerinas.openheadunit.aap.AapService.applyWirelessSettings(this, startWireless = true)
                updatePreferences()
            })
            SimpleSettingsPolicy.USB_CALLS_CARKIT -> items.add(SettingItem.ToggleSettingEntry(id,
                R.string.usb_bt_calls_carkit, R.string.usb_bt_calls_carkit_hint, settings.usbDongleCallsOnCarKit) { on ->
                settings.usbDongleCallsOnCarKit = on
                // The dongle's class of device and service records are set at start-up.
                UsbBtDongleManager.restartAsync(this, "calls setting changed")
                updatePreferences()
            })
            SimpleSettingsPolicy.SPEED_VOLUME -> items.add(SettingItem.ToggleSettingEntry(id,
                R.string.fiorino_speed_volume, R.string.fiorino_simple_speed_volume_hint,
                settings.speedVolumeEnabled) { onSpeedVolumeToggled(it) })
            SimpleSettingsPolicy.SPEECH_DUCKING -> items.add(SettingItem.ToggleSettingEntry(id,
                R.string.fiorino_ducking, R.string.fiorino_simple_ducking_hint,
                settings.automaticSpeechDucking) { settings.automaticSpeechDucking = it })
            SimpleSettingsPolicy.MIC_TEST -> items.add(SettingItem.SettingEntry(id, R.string.fiorino_mic_test,
                microphoneTestMessage, descriptionResId = R.string.fiorino_simple_mic_test_hint,
                isEnabled = !testing) { microphoneTest() })
            SimpleSettingsPolicy.AUTO_QUALITY -> items.add(SettingItem.ToggleSettingEntry(id,
                R.string.fiorino_auto_quality, R.string.fiorino_quality_description,
                settings.adaptiveVideoQuality) { settings.adaptiveVideoQuality = it; updatePreferences() })
            SimpleSettingsPolicy.DENSITY -> items.add(SettingItem.SettingEntry(id, R.string.fiorino_simple_density,
                if (settings.dpiPixelDensity == 0) "Otomatik" else "${settings.dpiPixelDensity} DPI",
                descriptionResId = R.string.fiorino_simple_density_hint) { pickDensity() })
            SimpleSettingsPolicy.DIAG_TRANSFER -> {
                val diagnostics = AutoDiagnostics.state
                items.add(SettingItem.SettingEntry(id, R.string.fiorino_diag_write, diagnosticStatus(diagnostics),
                    isEnabled = diagnostics !is AutoDiagnostics.State.Writing) { AutoDiagnostics.transferLogsNow() })
                items.add(SettingItem.InfoBanner("diagInfo", R.string.fiorino_diag_info))
            }
            SimpleSettingsPolicy.DIAG_LOGGING -> items.add(SettingItem.ToggleSettingEntry(id,
                R.string.fiorino_simple_diag_logging, R.string.fiorino_simple_diag_logging_hint,
                settings.fiorinoDiagnosticLogging) { settings.fiorinoDiagnosticLogging = it })
            SimpleSettingsPolicy.ALL_SETTINGS -> items.add(SettingItem.SettingEntry(id,
                R.string.fiorino_all_settings, "", descriptionResId = R.string.fiorino_all_settings_hint) {
                // SettingsActivity, which started this page for a result, then shows the full list.
                setResult(RESULT_SHOW_ALL)
                finish()
            })
            else -> throw IllegalStateException("No row for simple settings entry $id")
        }
    }

    private fun pickWirelessMethod() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.fiorino_wireless_method)
            .setItems(arrayOf(getString(R.string.fiorino_wireless_method_native),
                getString(R.string.fiorino_wireless_method_server))) { _, index ->
                if (index == 0) settings.configureNativeReceiver() else settings.configureHeadunitServerReceiver()
                com.andrerinas.openheadunit.aap.AapService.applyWirelessSettings(this, startWireless = true)
                updatePreferences()
            }.show()
    }

    private fun onSpeedVolumeToggled(on: Boolean) {
        settings.speedVolumeEnabled = on
        if (on && Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION), 60)
        }
    }

    private fun pickDensity() {
        MaterialAlertDialogBuilder(this).setItems(arrayOf("Otomatik", "Küçük — 140 DPI", "Orta — 160 DPI", "Büyük — 190 DPI", "Çok büyük — 220 DPI", "Dev — 260 DPI", "Özel")) { _, index ->
            if (index < 6) {
                settings.dpiPixelDensity = intArrayOf(0, 140, 160, 190, 220, 260)[index]
                if (index == 5) settings.dpiFloorOverride = true
                updatePreferences()
            } else customDpi()
        }.show()
    }

    /** Every expert Fiorino setting, as it was before the simple page existed. */
    private fun advancedItems(): List<SettingItem> {
        val advanced = mutableListOf<SettingItem>()
        advanced.add(SettingItem.CategoryHeader("advConnection", R.string.fiorino_connection))
        advanced.add(SettingItem.SettingEntry("nativeReceiver", R.string.fiorino_native_setup,
            "Native kablosuz Android Auto, açılışta bağlantı ve yeniden bağlanma") {
            startActivity(Intent(this, BluetoothSetupActivity::class.java))
        })
        advanced.add(SettingItem.SettingEntry("wirelessProfile", R.string.fiorino_wireless_profile,
            when (settings.wifiDirectBand) { 2 -> "2,4 GHz araç — 480p / 30 FPS"; 1 -> "5 GHz — destekleyen cihazlar"; else -> "Otomatik — 5 GHz, 2,4 GHz yedek" }) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.fiorino_wireless_profile)
                .setItems(arrayOf("Otomatik — destek varsa 5 GHz", "5 GHz — destekleyen cihazlar", "2,4 GHz araç — 480p / 30 FPS")) { _, index ->
                    settings.configureFiorinoWireless(index)
                    updatePreferences()
                }.show()
        })
        advanced.add(SettingItem.InfoBanner("applyInfo", R.string.fiorino_apply_info))
        advanced.add(SettingItem.CategoryHeader("advDiagnostics", R.string.fiorino_diagnostics))
        advanced.add(SettingItem.ToggleSettingEntry("wifiDebug", R.string.fiorino_wifi_debug, R.string.fiorino_wifi_debug_help,
            settings.fiorinoWifiDebug) { on ->
            settings.fiorinoWifiDebug = on
            DebugControl.apply(this, settings, announce = false)
            if (on && !DebugControl.running) ToastUtils.showToast(this, "Wi-Fi hata ayıklama açılamadı. Port kullanımda olabilir.", Toast.LENGTH_LONG, force = true)
            updatePreferences()
        })
        advanced.add(SettingItem.ToggleSettingEntry("otaUpdate", R.string.fiorino_ota, R.string.fiorino_ota_help,
            settings.fiorinoOta) { on -> settings.fiorinoOta = on; updatePreferences() })
        advanced.add(SettingItem.SettingEntry("otaAccessibility", R.string.fiorino_ota_accessibility,
            if (com.andrerinas.openheadunit.utils.ota.OtaManager.accessibilityEnabled(this)) "Açık" else "Kapalı — dokunup açın") {
            try { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (e: Exception) { ToastUtils.showToast(this, "Erişilebilirlik ayarları açılamadı", Toast.LENGTH_LONG, force = true) }
        })
        advanced.add(SettingItem.ToggleSettingEntry("screenLog", R.string.fiorino_screen_log, R.string.fiorino_screen_log_help,
            settings.fiorinoScreenLog) { on ->
            settings.fiorinoScreenLog = on
            com.andrerinas.openheadunit.utils.ScreenLogControl.apply(this, settings)
            updatePreferences()
        })
        advanced.add(SettingItem.SettingEntry("screenLogOpen", R.string.fiorino_screen_log_open, "") {
            com.andrerinas.openheadunit.utils.ScreenLogControl.openScreen(this)
        })
        if (settings.fiorinoScreenLog && !com.andrerinas.openheadunit.utils.ScreenLogControl.canDrawOverlays(this)) {
            advanced.add(SettingItem.SettingEntry("overlayPermission", R.string.fiorino_overlay_permission,
                getString(R.string.fiorino_overlay_permission_hint)) {
                val message = com.andrerinas.openheadunit.utils.ScreenLogControl.openOverlayPermission(this)
                ToastUtils.showToast(this, message, Toast.LENGTH_LONG, force = true)
            })
        }
        advanced.add(SettingItem.ToggleSettingEntry("usbLog", R.string.fiorino_usb_log, R.string.fiorino_usb_log_help,
            settings.fiorinoUsbLog) { on ->
            settings.fiorinoUsbLog = on
            if (on) com.andrerinas.openheadunit.utils.UsbLogWriter.start(this)
            else com.andrerinas.openheadunit.utils.UsbLogWriter.stop()
            updatePreferences()
        })
        val dumpState = AutoDiagnostics.state
        advanced.add(SettingItem.SettingEntry("btDump", R.string.fiorino_diag_dump_expert, diagnosticStatus(dumpState),
            isEnabled = dumpState !is AutoDiagnostics.State.Writing) { AutoDiagnostics.forceDump() })
        if (settings.fiorinoUsbLog) {
            advanced.add(SettingItem.InfoBanner("usbLogInfo", R.string.fiorino_usb_log,
                com.andrerinas.openheadunit.utils.UsbLogWriter.status))
        }
        if (DebugControl.running) {
            val urls = DebugControl.urls().ifEmpty { listOf("Ağ bağlantısı bulunamadı") }
            val p2p = DebugInfo.p2pSsid?.let { "\nWi-Fi Direct: $it / ${DebugInfo.p2pPassphrase}" } ?: ""
            advanced.add(SettingItem.InfoBanner("wifiDebugInfo", R.string.fiorino_wifi_debug,
                "${urls.joinToString("\n")}\nPIN: ${DebugControl.pin}$p2p"))
        }
        advanced.add(SettingItem.CategoryHeader("sound", R.string.fiorino_sound))
        advanced.add(SettingItem.ToggleSettingEntry("speechDucking", R.string.fiorino_ducking, null,
            settings.automaticSpeechDucking) { settings.automaticSpeechDucking = it })
        advanced.add(SettingItem.SliderSettingEntry("speechLevel", R.string.fiorino_speech_level,
            "${settings.speechMediaPercent}%", settings.speechMediaPercent.toFloat(), 0f, 100f, 1f) {
            settings.speechMediaPercent = it.toInt()
        })
        advanced.add(SettingItem.ToggleSettingEntry("speedVolume", R.string.fiorino_speed_volume,
            R.string.fiorino_speed_description, settings.speedVolumeEnabled) { onSpeedVolumeToggled(it) })
        val volumeOutput = when (SpeedVolumeController.output) {
            SpeedVolumeController.Output.MICRONTEK -> R.string.fiorino_speed_output_microntek
            SpeedVolumeController.Output.ANDROID -> R.string.fiorino_speed_output_android
            SpeedVolumeController.Output.UNAVAILABLE -> R.string.fiorino_speed_output_unavailable
            null -> R.string.fiorino_speed_output_waiting
        }
        val speedStatus = when (SpeedStatusPolicy.of(VehicleSpeed.availability(),
            GpsHealth.condition(android.os.SystemClock.elapsedRealtime()))) {
            SpeedStatusKind.ACTIVE -> {
                val source = when (VehicleSpeed.currentSource()) {
                    SpeedSource.CANBUS -> R.string.fiorino_speed_source_canbus
                    SpeedSource.GPS_DERIVED -> R.string.fiorino_speed_source_gps_derived
                    SpeedSource.NMEA -> R.string.fiorino_speed_source_nmea
                    else -> R.string.fiorino_speed_source_gps
                }
                "${getString(R.string.fiorino_speed_kmh, VehicleSpeed.current()?.toInt() ?: 0)} (${getString(source)})"
            }
            SpeedStatusKind.NO_PERMISSION -> getString(R.string.fiorino_speed_no_permission)
            SpeedStatusKind.GPS_OFF -> getString(R.string.fiorino_speed_gps_off)
            SpeedStatusKind.NO_SIGNAL -> getString(R.string.fiorino_speed_gps_nosignal, GpsHealth.satellitesInView)
            SpeedStatusKind.FIX_NO_SPEED -> getString(R.string.fiorino_speed_gps_fix_nospeed)
            SpeedStatusKind.NO_SOURCE -> getString(R.string.fiorino_speed_none)
            SpeedStatusKind.WAITING -> getString(R.string.fiorino_speed_gps_waiting)
        }
        val clockSkew = ClockSkew.snapshot()?.takeIf { it.ageMs <= 120_000L }?.skewMs
        val clockText = clockSkew?.let { skew ->
            ClockSkewPolicy.statusText(skew)?.let {
                getString(if (skew > 0) R.string.fiorino_clock_behind else R.string.fiorino_clock_ahead, ClockSkewPolicy.durationText(skew))
            }
        }
        advanced.add(SettingItem.InfoBanner("speedStatus", R.string.fiorino_speed_volume,
            "${getString(volumeOutput)} · $speedStatus" + (clockText?.let { " · $it" } ?: "")))
        advanced.add(SettingItem.SliderSettingEntry("speedStart", R.string.fiorino_speed_start,
            getString(R.string.fiorino_speed_kmh, settings.speedVolumeStartKmh), settings.speedVolumeStartKmh.toFloat(), 10f, 100f, 5f) {
            settings.speedVolumeStartKmh = it.toInt()
        })
        advanced.add(SettingItem.SliderSettingEntry("speedEvery", R.string.fiorino_speed_every,
            getString(R.string.fiorino_speed_kmh, settings.speedVolumeEveryKmh), settings.speedVolumeEveryKmh.toFloat(), 5f, 30f, 5f) {
            settings.speedVolumeEveryKmh = it.toInt()
        })
        advanced.add(SettingItem.SliderSettingEntry("speedStepsPerBand", R.string.fiorino_speed_steps_per_band,
            "+${settings.speedVolumeStepsPerBand}", settings.speedVolumeStepsPerBand.toFloat(), 1f, 3f, 1f) {
            settings.speedVolumeStepsPerBand = it.toInt()
        })
        advanced.add(SettingItem.SliderSettingEntry("speedBoost", R.string.fiorino_speed_boost,
            "+${settings.speedVolumeMaxBoost}", settings.speedVolumeMaxBoost.toFloat(), 1f, 12f, 1f) {
            settings.speedVolumeMaxBoost = it.toInt()
        })
        val bands = SpeedBands(settings.speedVolumeStartKmh, settings.speedVolumeEveryKmh,
            settings.speedVolumeStepsPerBand, settings.speedVolumeMaxBoost)
        advanced.add(SettingItem.InfoBanner("speedBandsExample", R.string.fiorino_speed_bands_example,
            getString(R.string.fiorino_speed_bands_example, speedBandsExample(bands))))
        advanced.add(SettingItem.CategoryHeader("microphone", R.string.microphone_settings))
        advanced.add(SettingItem.ToggleSettingEntry("autoMicrophone", R.string.fiorino_auto_microphone, null,
            settings.automaticMicrophone) { settings.automaticMicrophone = it; updatePreferences() })
        val sources = arrayOf("Varsayılan", "Mikrofon", "Ses tanıma", "Sesli iletişim", "Bluetooth SCO")
        advanced.add(SettingItem.SettingEntry("micSource", R.string.fiorino_mic_source,
            if (settings.automaticMicrophone) "Otomatik" else sources.getOrElse(settings.micInputSource) { "Varsayılan" }) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.fiorino_mic_source).setItems(sources) { _, index ->
                settings.micInputSource = index
                settings.automaticMicrophone = false
                updatePreferences()
            }.show()
        })
        advanced.add(SettingItem.SettingEntry("micRate", R.string.fiorino_mic_rate,
            "${settings.micSampleRate / 1000} kHz") {
            MaterialAlertDialogBuilder(this).setItems(arrayOf("16 kHz", "48 kHz yedek")) { _, index ->
                settings.micSampleRate = if (index == 0) 16000 else 48000
                updatePreferences()
            }.show()
        })
        advanced.add(SettingItem.SettingEntry("micTest", R.string.fiorino_mic_test,
            microphoneTestMessage, isEnabled = !testing) { microphoneTest() })
        advanced.add(SettingItem.CategoryHeader("display", R.string.fiorino_display))
        advanced.add(SettingItem.ToggleSettingEntry("autoQuality", R.string.fiorino_auto_quality,
            R.string.fiorino_quality_description, settings.adaptiveVideoQuality) { settings.adaptiveVideoQuality = it; updatePreferences() })
        advanced.add(SettingItem.SettingEntry("videoProfile", R.string.fiorino_video_profile,
            if (settings.adaptiveVideoQuality) "Otomatik" else "${if (settings.resolutionId == 2) "720p" else "480p"} / 30 FPS") {
            MaterialAlertDialogBuilder(this).setItems(arrayOf("Otomatik — 480p başlangıç", "480p / 30 FPS", "720p / 30 FPS")) { _, index ->
                settings.adaptiveVideoQuality = index == 0
                settings.resolutionId = if (index == 2) 2 else 1
                settings.fpsLimit = 30
                settings.videoCodec = "H.264"
                updatePreferences()
            }.show()
        })
        advanced.add(SettingItem.SettingEntry("density", R.string.fiorino_density,
            if (settings.dpiPixelDensity == 0) "Otomatik" else "${settings.dpiPixelDensity} DPI") {
            pickDensity()
        })
        advanced.add(SettingItem.ToggleSettingEntry("densityOverride", R.string.fiorino_density_override,
            R.string.fiorino_density_override_hint, settings.dpiFloorOverride) {
            settings.dpiFloorOverride = it
        })
        advanced.add(SettingItem.CategoryHeader("device", R.string.fiorino_device))
        val pm = packageManager
        advanced.add(SettingItem.InfoBanner("deviceInfo", R.string.fiorino_device,
            "Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT} • ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                "${Build.SUPPORTED_ABIS.joinToString()} • USB Host ${pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST)} • Wi-Fi Direct ${pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)}"))
        return advanced
    }

    companion object {
        /** Open the expert list instead of the everyday page. */
        const val EXTRA_ADVANCED = "fiorino-advanced"
        /** Result of the simple page when the user asked for the full settings. */
        const val RESULT_SHOW_ALL = RESULT_FIRST_USER
        /** The "Teşhis kaydı" row is bound to Settings.fiorinoDiagnosticLogging. */
        private const val DIAGNOSTIC_LOGGING_AVAILABLE = true
    }

    private fun customDpi() {
        val input = EditText(this).apply { inputType = 2; hint = "100–300" }
        MaterialAlertDialogBuilder(this).setTitle("Özel DPI").setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                val value = input.text.toString().toIntOrNull()
                if (value != null && value in 100..300) { settings.dpiPixelDensity = value; updatePreferences() }
                else ToastUtils.showToast(this, "100–300 arasında bir değer gir.", Toast.LENGTH_LONG, force = true)
            }.setNegativeButton("Vazgeç", null).show()
    }

    private fun microphoneTest() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!settings.automaticMicrophone && settings.micInputSource == 4) {
            ToastUtils.showToast(this, "Bluetooth SCO mikrofonunu Android Auto asistanı açıkken dene.", Toast.LENGTH_LONG, force = true)
            return
        }
        if (testing || App.provide(this).commManager.isConnected) {
            ToastUtils.showToast(this, "Mikrofon testinden önce bağlantıyı kapat.", Toast.LENGTH_LONG, force = true)
            return
        }
        testing = true
        val generation = testGeneration.incrementAndGet()
        microphoneTestMessage = "Mikrofon deneniyor. Kısa bir cümle söyle…"
        updatePreferences()
        Thread {
            var record: AudioRecord? = null
            var message = "Mikrofona erişilemedi."
            try {
                val sources = if (settings.automaticMicrophone) listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.DEFAULT, MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    else listOf(when (settings.micInputSource) {
                        1 -> MediaRecorder.AudioSource.MIC
                        2 -> MediaRecorder.AudioSource.VOICE_RECOGNITION
                        3 -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                        else -> MediaRecorder.AudioSource.DEFAULT
                    })
                for (source in sources) {
                    if (generation != testGeneration.get()) break
                    val size = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    if (size <= 0) break
                    record = AudioRecord(source, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(size, 3200))
                    testRecord = record
                    if (generation != testGeneration.get()) break
                    if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); record = null; continue }
                    record.startRecording()
                    val buffer = ShortArray(1600)
                    var peak = 0
                    var samples = 0
                    while (samples < 32000 && generation == testGeneration.get()) {
                        val count = record.read(buffer, 0, buffer.size)
                        if (count <= 0) break
                        repeat(count) { peak = maxOf(peak, kotlin.math.abs(buffer[it].toInt())) }
                        samples += count
                    }
                    message = "Giriş $source / 16 kHz / tepe seviye %${peak * 100 / 32768}. " +
                        if (peak > 0) "Ses alındı. Netliği araçta asistanla kontrol et." else "Ses alınmadı. Elle başka giriş seçip tekrar dene."
                    break
                }
            } catch (_: Exception) { message = "Mikrofon açılamadı. İzinleri ve giriş seçimini kontrol et." }
            finally {
                try { record?.stop() } catch (_: Exception) { }
                try { record?.release() } catch (_: Exception) { }
                if (testRecord === record) testRecord = null
                if (generation == testGeneration.get()) testing = false
            }
            runOnUiThread {
                if (generation == testGeneration.get() && !isFinishing && !isDestroyed) {
                    microphoneTestMessage = message
                    updatePreferences()
                }
            }
        }.start()
    }

    override fun onStop() {
        AutoDiagnostics.removeListener(diagnosticsListener)
        UsbBtDongleManager.removeStatusListener(usbBluetoothListener)
        testGeneration.incrementAndGet()
        testing = false
        try { testRecord?.stop() } catch (_: Exception) { }
        super.onStop()
    }

    private fun speedBandsExample(bands: SpeedBands): String {
        val parts = ArrayList<String>()
        var last = 0
        var speed = bands.startKmh
        while (parts.size < 4 && speed <= 250) {
            val boost = bands.boostAt(speed.toFloat())
            if (boost == last) break
            parts += "$speed km/sa'da +$boost"
            last = boost
            speed += bands.everyKmh
        }
        return parts.joinToString(", ") + if (last > 0 && bands.boostAt(speed.toFloat()) == last && parts.size < 4) "" else " …"
    }
}
