package com.andrerinas.openheadunit.utils.debug

import android.content.Context
import android.widget.Toast
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.ToastUtils

/** Starts and stops the Wi-Fi debug server according to the "Wi-Fi hata ayıklama" setting. */
object DebugControl {
    @Volatile private var server: DebugServer? = null

    val running: Boolean get() = server?.running == true
    val pin: String? get() = if (running) pinInUse else null
    @Volatile private var pinInUse: String? = null

    /** Applies the setting. [announce] shows the PIN as a toast, the one place it is pushed at the user. */
    @Synchronized
    fun apply(context: Context, settings: Settings, announce: Boolean) {
        if (!settings.fiorinoWifiDebug) { stop(); return }
        if (running) return
        val code = settings.fiorinoWifiDebugPin
        val s = DebugServer(AndroidDebugBackend(context), code, CompositeDebugExtension(listOf(com.andrerinas.openheadunit.utils.ota.OtaDebugExtension(context), HotBtstackExtension(context))))
        if (!s.start()) {
            if (announce) ToastUtils.showToast(context, "Wi-Fi hata ayıklama açılamadı: ${DebugServer.PORT} portu kullanımda", Toast.LENGTH_LONG, force = true)
            return
        }
        server = s; pinInUse = code
        DebugNsd.register(context, s.boundPort)
        val app = context.applicationContext
        Thread({ AdbProbe.run() }, "AdbProbe").apply { isDaemon = true; start() }
        AppLog.i("DebugControl: Wi-Fi debug on, port ${s.boundPort}, PIN $code, addresses ${urls().joinToString()}")
        if (announce) ToastUtils.showToast(app, "Wi-Fi hata ayıklama açık · PIN $code · port ${s.boundPort}", Toast.LENGTH_LONG, force = true)
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null; pinInUse = null
        DebugNsd.unregister()
        s.stop()
    }

    /** Re-runs the adb probe in the background (settings page button). */
    fun probeAdbAsync() { Thread({ AdbProbe.run() }, "AdbProbe").apply { isDaemon = true; start() } }

    fun urls(): List<String> = AdbProbe.ownIpv4().map { "http://$it:${DebugServer.PORT}" }
}
