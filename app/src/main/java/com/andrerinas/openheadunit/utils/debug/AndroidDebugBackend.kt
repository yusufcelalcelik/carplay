package com.andrerinas.openheadunit.utils.debug

import android.content.Context
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.ConnectionStageTracker
import com.andrerinas.openheadunit.fiorino.ClockSkew
import com.andrerinas.openheadunit.fiorino.ClockSkewPolicy
import com.andrerinas.openheadunit.fiorino.GpsHealth
import com.andrerinas.openheadunit.fiorino.SystemVolume
import com.andrerinas.openheadunit.utils.ScreenLogControl
import com.andrerinas.openheadunit.fiorino.SpeedVolumeController
import com.andrerinas.openheadunit.fiorino.VehicleSpeed
import com.andrerinas.openheadunit.utils.AutoDiagnostics
import com.andrerinas.openheadunit.utils.LogFilePolicy
import com.andrerinas.openheadunit.utils.LogFilesHelper
import com.andrerinas.openheadunit.utils.LogRing
import com.andrerinas.openheadunit.utils.NetworkAddresses
import com.andrerinas.openheadunit.utils.UsbLogWriter
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class AndroidDebugBackend(context: Context) : DebugBackend {
    private val app = context.applicationContext
    private val startedAtMs = SystemClock.elapsedRealtime()
    private val volume = SystemVolume(app)

    override fun status(): Map<String, Any?> {
        val now = SystemClock.elapsedRealtime()
        val s = LinkedHashMap<String, Any?>()
        s["app"] = appInfo()
        s["uptimeS"] = (now - startedAtMs) / 1000
        s["connection"] = connection()
        s["wifi"] = wifi()
        s["speed"] = speed(now)
        s["volume"] = volume.status().toMap()
        s["clock"] = clock()
        s["clockSkewMs"] = ClockSkew.snapshot(now)?.skewMs
        s["screenLog"] = mapOf("enabled" to com.andrerinas.openheadunit.App.provide(app).settings.fiorinoScreenLog,
            "overlayAllowed" to ScreenLogControl.canDrawOverlays(app))
        s["usb"] = usb()
        s["hotBtstack"] = com.andrerinas.openheadunit.connection.bluetooth.usbdongle.hot.BtStackLoader.status(app)
        s["adb"] = AdbProbe.last?.toMap() ?: "henüz denenmedi"
        s["log"] = mapOf("ringLines" to LogRing.since(0).second.size, "dirs" to logDirs().map { it.path },
            "files" to logFiles().take(10).map { "${it.name} ${it.length() / 1024} KB" })
        return s
    }

    private fun appInfo(): Map<String, Any?> {
        val info = try { app.packageManager.getPackageInfo(app.packageName, 0) } catch (_: Exception) { null }
        return mapOf(
            "package" to app.packageName, "version" to info?.versionName,
            "versionCode" to info?.let { @Suppress("DEPRECATION") it.versionCode },
            "debugBuild" to BuildConfig.DEBUG, "git" to BuildConfig.GIT_SHA, "buildTimeMs" to BuildConfig.BUILD_TIME_MS,
            "lastUpdateTime" to info?.lastUpdateTime, "ota" to com.andrerinas.openheadunit.utils.ota.OtaManager.status(app),
            "android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
        )
    }

    private fun connection(): Map<String, Any?> = try {
        val comm = App.provide(app).commManager
        val state = comm.connectionState.value
        val live = state !is CommManager.ConnectionState.Disconnected && state !is CommManager.ConnectionState.Error
        mapOf(
            "state" to state.javaClass.simpleName,
            "kind" to if (!live) "none" else if (comm.isWirelessSession) "wireless" else "wired",
            "busy" to comm.isBusy,
            "stage" to ConnectionStageTracker.stage.value?.name,
            "p2pFrequencyMhz" to ConnectionStageTracker.network.value?.frequencyMhz,
            "serviceRunning" to (AapService.instance != null),
            "wifiDirectName" to AapService.wifiDirectName.value,
        )
    } catch (e: Exception) { mapOf("error" to (e.message ?: e.javaClass.simpleName)) }

    private fun wifi(): Map<String, Any?> {
        val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val ifaces = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.map { n ->
                mapOf("name" to n.name, "ipv4" to n.inetAddresses.toList().filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress })
            }
        } catch (_: Exception) { emptyList() }
        return mapOf(
            "enabled" to try { wm?.isWifiEnabled } catch (_: Exception) { null },
            "stationIp" to NetworkAddresses.stationIpv4(app),
            "interfaces" to ifaces,
            "p2p" to mapOf("ssid" to DebugInfo.p2pSsid, "passphrase" to DebugInfo.p2pPassphrase,
                "interface" to DebugInfo.p2pInterface, "note" to "Mac: bu SSID/parola ile katil, birim genellikle 192.168.49.1"),
            "debugUrls" to ifaces.flatMap { i -> (i["ipv4"] as List<*>).map { "http://$it:${DebugServer.PORT}" } },
        )
    }

    private fun speed(now: Long): Map<String, Any?> {
        val snap = VehicleSpeed.snapshot()
        return mapOf(
            "rawKmh" to snap.rawKmh, "smoothedKmh" to snap.smoothedKmh, "source" to snap.source?.label, "rawAgeMs" to snap.rawAgeMs,
            "availability" to VehicleSpeed.availability().name,
            "volumeOutput" to SpeedVolumeController.output?.name,
            "gps" to mapOf("condition" to GpsHealth.condition(now).name, "satellitesInView" to GpsHealth.satellitesInView,
                "satellitesUsed" to GpsHealth.satellitesUsed,
                "lastFixAgeMs" to GpsHealth.lastFixElapsedMs.takeIf { it > 0 }?.let { now - it },
                "nmeaSentences" to GpsHealth.nmeaSentences),
        )
    }

    private fun clock(): Map<String, Any?> {
        val snap = ClockSkew.snapshot()
        return mapOf("skewMs" to snap?.skewMs, "measuredAgoMs" to snap?.ageMs, "source" to snap?.source,
            "text" to ClockSkewPolicy.statusText(snap?.skewMs), "note" to "skewMs = GPS UTC - sistem saati (pozitif: teyp geride)")
    }

    private fun usb(): Any = try {
        val um = app.getSystemService(Context.USB_SERVICE) as UsbManager
        um.deviceList.values.map { d ->
            mapOf("name" to d.deviceName, "vid" to "%04x".format(d.vendorId), "pid" to "%04x".format(d.productId),
                "class" to d.deviceClass, "interfaces" to d.interfaceCount,
                "product" to (if (Build.VERSION.SDK_INT >= 21) d.productName else null),
                "manufacturer" to (if (Build.VERSION.SDK_INT >= 21) d.manufacturerName else null))
        }
    } catch (e: Exception) { "okunamadı: ${e.message}" }

    override fun action(name: String, params: Map<String, String>): Pair<Boolean, String> {
        com.andrerinas.openheadunit.utils.AppLog.i("DebugServer: action $name")
        return when (name) {
            "transfer-logs" -> { AutoDiagnostics.transferLogsNow(); true to "aktarma istendi (flash bellek yoksa sonuç ayarlar sayfasında görünür)" }
            "adb-probe" -> { val r = AdbProbe.run(); true to r.verdict }
            "volume" -> {
                val step = params["step"]?.trim()?.toIntOrNull() ?: return false to "step=N gerekli"
                volume.setStep(step, null)
            }
            "volume-up" -> volume.setStep(null, +1)
            "volume-down" -> volume.setStep(null, -1)
            "mute" -> when (params["on"]?.trim()) {
                "1", "true", "on" -> volume.setMute(true)
                "0", "false", "off" -> volume.setMute(false)
                else -> false to "on=1|0 gerekli"
            }
            "screen-log" -> {
                val on = when (params["on"]?.trim()) { "1", "true", "on" -> true; "0", "false", "off" -> false
                    else -> return false to "on=1|0 gerekli" }
                val settings = com.andrerinas.openheadunit.App.provide(app).settings
                settings.fiorinoScreenLog = on
                ScreenLogControl.apply(app, settings)
                true to "ekranda log ${if (on) "açık" else "kapalı"}" +
                    if (on && !ScreenLogControl.canDrawOverlays(app)) " (üstte gösterim izni verilmemiş: yalnızca log ekranı)" else ""
            }
            "screen-log-open" -> true to ScreenLogControl.openScreen(app)
            "overlay-permission" -> true to ScreenLogControl.openOverlayPermission(app)
            "reconnect" -> onMain { it.debugReconnect() }
            "restart-wifi-direct" -> onMain { it.debugRestartWifiDirect() }
            else -> false to "bilinmeyen işlem"
        }
    }

    private fun onMain(block: (AapService) -> String): Pair<Boolean, String> {
        val service = AapService.instance ?: return false to "servis çalışmıyor"
        val latch = CountDownLatch(1)
        var result = "zaman aşımı"
        var ok = false
        Handler(Looper.getMainLooper()).post {
            try { result = block(service); ok = true } catch (e: Exception) { result = e.message ?: e.javaClass.simpleName }
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        return ok to result
    }

    private fun logDirs(): List<File> {
        val dirs = LinkedHashSet<File>()
        dirs += File(app.filesDir, LogFilePolicy.DIR_NAME)
        UsbLogWriter.activeDir?.let { dirs += it }
        LogFilesHelper.resolveLogDirectory(app, null, true)?.let { dirs += it }
        return dirs.toList()
    }

    override fun logFiles(): List<File> = logDirs().flatMap { dir ->
        (try { dir.listFiles() } catch (_: SecurityException) { null } ?: emptyArray<File>()).filter {
            it.isFile && (LogFilePolicy.isLogName(it.name) || it.name.startsWith(LogFilesHelper.LOG_FILE_PREFIX))
        }
    }.sortedByDescending { it.lastModified() }

    override fun tail(n: Int): List<String> {
        val ring = LogRing.since(0).second
        if (ring.size >= n) return ring.takeLast(n)
        val newest = logFiles().firstOrNull()
        return LogTail.merge(ring, newest?.let { LogTail.lastLines(it, n) } ?: emptyList(), newest?.name, n)
    }

    /** `logcat -d -v time` with fixed arguments. As an ordinary app on API 25 it shows only this app's lines. */
    override fun logcat(maxLines: Int): String {
        val lines = ArrayDeque<String>()
        val process = try { ProcessBuilder("logcat", "-d", "-v", "time").redirectErrorStream(true).start() }
            catch (e: Exception) { return "logcat baslatilamadi: ${e.message}\n" }
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine { l ->
                    synchronized(lines) { lines.addLast(l); if (lines.size > maxLines) lines.removeFirst() }
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
        reader.join(6000)
        if (reader.isAlive) process.destroy()
        val text = synchronized(lines) { lines.joinToString("\n") }
        return "# logcat -d -v time (uygulama kullanicisi; Android 7'de yalnizca bu uygulamanin satirlari gorunur)\n$text\n"
    }
}

