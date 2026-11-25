package com.andrerinas.openheadunit.utils.debug

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.andrerinas.openheadunit.utils.AppLog

/** Advertises the debug server as _fiorinodebug._tcp so the Mac script can find it with dns-sd. */
object DebugNsd {
    const val SERVICE_TYPE = "_fiorinodebug._tcp."
    private var manager: NsdManager? = null
    private var listener: NsdManager.RegistrationListener? = null

    @Synchronized
    fun register(context: Context, port: Int) {
        if (listener != null) return
        try {
            val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) { AppLog.i("DebugNsd: advertised as ${info.serviceName} $SERVICE_TYPE on $port") }
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { AppLog.w("DebugNsd: registration failed ($errorCode)"); clear() }
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            }
            val info = NsdServiceInfo().apply {
                serviceName = "Fiorino-debug"
                serviceType = SERVICE_TYPE
                setPort(port)
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            manager = nsd; listener = l
        } catch (e: Exception) {
            AppLog.w("DebugNsd: could not advertise: ${e.message}")
        }
    }

    @Synchronized
    fun unregister() {
        val m = manager; val l = listener
        clear()
        if (m != null && l != null) try { m.unregisterService(l) } catch (_: Exception) {}
    }

    @Synchronized private fun clear() { manager = null; listener = null }
}
