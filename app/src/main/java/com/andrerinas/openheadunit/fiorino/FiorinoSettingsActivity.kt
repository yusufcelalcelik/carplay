package com.andrerinas.openheadunit.fiorino

import com.andrerinas.openheadunit.R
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
import com.andrerinas.openheadunit.utils.ToastUtils

/** Small vehicle-specific setup surface. Projection and transports remain in the upstream engine. */
class FiorinoSettingsActivity : VehiclePreferencesActivity() {
    override val titleResource = R.string.fiorino_settings
    private var microphoneTestMessage = "Mikrofon testine hazır."
    @Volatile private var testing = false
    @Volatile private var testRecord: AudioRecord? = null
    private val testGeneration = java.util.concurrent.atomic.AtomicInteger()
    /** Memory only: the screen opens with the advanced settings collapsed every time. */
    private var advancedExpanded = false
    private val diagnosticsListener = AutoDiagnostics.Listener {
        if (!isFinishing && !isDestroyed) updatePreferences()
    }

    private fun diagnosticStatus(state: AutoDiagnostics.State): String = when (state) {
        is AutoDiagnostics.State.Writing -> getString(R.string.fiorino_diag_status_writing, state.progress)
        is AutoDiagnostics.State.Done -> getString(R.string.fiorino_diag_status_done, state.folderPath)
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
    }

    override fun onResume() {
        super.onResume()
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
        val items = mutableListOf<SettingItem>()
        val advanced = mutableListOf<SettingItem>()
        // First screenful: the wireless method, the phone, and the diagnostics button. Nothing else.
        items.add(SettingItem.CategoryHeader("connection", R.string.fiorino_connection_category))
        val wirelessMethod = WirelessMethodPolicy.current(settings.wifiConnectionMode)
        items.add(SettingItem.SettingEntry("wirelessMethod", R.string.fiorino_wireless_method,
            getString(when (wirelessMethod) {
                WirelessMethodPolicy.Method.NATIVE -> R.string.fiorino_wireless_method_native
                WirelessMethodPolicy.Method.HEADUNIT_SERVER -> R.string.fiorino_wireless_method_server
                WirelessMethodPolicy.Method.OTHER -> R.string.fiorino_wireless_method_other
            })) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.fiorino_wireless_method)
                .setItems(arrayOf(getString(R.string.fiorino_wireless_method_native),
                    getString(R.string.fiorino_wireless_method_server))) { _, index ->
                    if (index == 0) settings.configureNativeReceiver() else settings.configureHeadunitServerReceiver()
                    com.andrerinas.openheadunit.aap.AapService.applyWirelessSettings(this, startWireless = true)
                    updatePreferences()
                }.show()
        })
        if (wirelessMethod == WirelessMethodPolicy.Method.HEADUNIT_SERVER) {
            items.add(SettingItem.InfoBanner("headunitServerInfo", R.string.fiorino_headunit_server_steps))
        }
        items.add(SettingItem.SettingEntry("projectionPhone", R.string.fiorino_select_phone,
            "Android Auto veya CarPlay • hangi telefona bağlanmak istiyorsun?") {
            com.andrerinas.openheadunit.fiorino.ProjectionPhonePicker.show(this, explicit = true)
        })
        items.add(SettingItem.CategoryHeader("diagnostics", R.string.fiorino_diagnostics))
        val diagnostics = AutoDiagnostics.state
        items.add(SettingItem.SettingEntry("diagWrite", R.string.fiorino_diag_write, diagnosticStatus(diagnostics),
            isEnabled = diagnostics !is AutoDiagnostics.State.Writing) { AutoDiagnostics.forceDump() })
        items.add(SettingItem.InfoBanner("diagInfo", R.string.fiorino_diag_info))
        items.add(SettingItem.SettingEntry("advanced", R.string.fiorino_advanced,
            if (advancedExpanded) "Açık — kapatmak için dokun" else "Kapalı — açmak için dokun") {
            advancedExpanded = !advancedExpanded
            updatePreferences()
        })
        // Everything that used to be on this screen, unchanged, behind the one entry above.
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
        advanced.add(SettingItem.ToggleSettingEntry("logViewer", R.string.fiorino_log_viewer, R.string.fiorino_log_viewer_help,
            com.andrerinas.openheadunit.utils.LogViewerServer.running) { on ->
            val ok = if (on) com.andrerinas.openheadunit.utils.LogViewerServer.start()
                else { com.andrerinas.openheadunit.utils.LogViewerServer.stop(); true }
            if (!ok) ToastUtils.showToast(this, "Log görüntüleyici açılamadı. Port kullanımda olabilir.", Toast.LENGTH_LONG, force = true)
            updatePreferences()
        })
        advanced.add(SettingItem.ToggleSettingEntry("usbLog", R.string.fiorino_usb_log, R.string.fiorino_usb_log_help,
            settings.fiorinoUsbLog) { on ->
            settings.fiorinoUsbLog = on
            if (on) com.andrerinas.openheadunit.utils.UsbLogWriter.start(this)
            else com.andrerinas.openheadunit.utils.UsbLogWriter.stop()
            updatePreferences()
        })
        if (settings.fiorinoUsbLog) {
            advanced.add(SettingItem.InfoBanner("usbLogInfo", R.string.fiorino_usb_log,
                com.andrerinas.openheadunit.utils.UsbLogWriter.status))
        }
        if (com.andrerinas.openheadunit.utils.LogViewerServer.running) {
            val viewer = com.andrerinas.openheadunit.utils.LogViewerServer
            val urls = viewer.addresses().ifEmpty { listOf("Ağ bağlantısı bulunamadı") }
            advanced.add(SettingItem.InfoBanner("logViewerInfo", R.string.fiorino_log_viewer,
                "${urls.joinToString("\n")}\nPIN: ${viewer.pin}"))
        }
        advanced.add(SettingItem.CategoryHeader("sound", R.string.fiorino_sound))
        advanced.add(SettingItem.ToggleSettingEntry("speechDucking", R.string.fiorino_ducking, null,
            settings.automaticSpeechDucking) { settings.automaticSpeechDucking = it })
        advanced.add(SettingItem.SliderSettingEntry("speechLevel", R.string.fiorino_speech_level,
            "${settings.speechMediaPercent}%", settings.speechMediaPercent.toFloat(), 0f, 100f, 1f) {
            settings.speechMediaPercent = it.toInt()
        })
        advanced.add(SettingItem.ToggleSettingEntry("speedVolume", R.string.fiorino_speed_volume,
            R.string.fiorino_speed_description, settings.speedVolumeEnabled) {
            settings.speedVolumeEnabled = it
            if (it && Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION), 60)
            }
        })
        val volumeOutput = when (SpeedVolumeController.output) {
            SpeedVolumeController.Output.MICRONTEK -> R.string.fiorino_speed_output_microntek
            SpeedVolumeController.Output.ANDROID -> R.string.fiorino_speed_output_android
            SpeedVolumeController.Output.UNAVAILABLE -> R.string.fiorino_speed_output_unavailable
            null -> R.string.fiorino_speed_output_waiting
        }
        val speedStatus = VehicleSpeed.current()?.let { getString(R.string.fiorino_speed_kmh, it.toInt()) }
            ?: getString(R.string.fiorino_speed_gps_waiting)
        advanced.add(SettingItem.InfoBanner("speedStatus", R.string.fiorino_speed_volume,
            "${getString(volumeOutput)} · $speedStatus"))
        advanced.add(SettingItem.SliderSettingEntry("speedBoost", R.string.fiorino_speed_boost,
            "${settings.speedVolumeBoost}", settings.speedVolumeBoost.toFloat(), 0f, 6f, 1f) {
            settings.speedVolumeBoost = it.toInt()
        })
        val speedOptions = (30..150 step 15).toList()
        advanced.add(SettingItem.SettingEntry("speedFullBoost", R.string.fiorino_speed_full_boost,
            getString(R.string.fiorino_speed_kmh, settings.speedVolumeFullBoostKmh)) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.fiorino_speed_full_boost)
                .setSingleChoiceItems(
                    speedOptions.map { getString(R.string.fiorino_speed_kmh, it) }.toTypedArray(),
                    speedOptions.indexOf(settings.speedVolumeFullBoostKmh)
                ) { dialog, index ->
                    settings.speedVolumeFullBoostKmh = speedOptions[index]
                    dialog.dismiss()
                    updatePreferences()
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        })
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
            MaterialAlertDialogBuilder(this).setItems(arrayOf("Otomatik", "Küçük — 140 DPI", "Orta — 160 DPI", "Büyük — 190 DPI", "Çok büyük — 220 DPI", "Dev — 260 DPI", "Özel")) { _, index ->
                if (index < 6) {
                    settings.dpiPixelDensity = intArrayOf(0, 140, 160, 190, 220, 260)[index]
                    if (index == 5) settings.dpiFloorOverride = true
                    updatePreferences()
                } else customDpi()
            }.show()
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
        if (advancedExpanded) items.addAll(advanced)
        showPreferences(items)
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
        testGeneration.incrementAndGet()
        testing = false
        try { testRecord?.stop() } catch (_: Exception) { }
        super.onStop()
    }
}
