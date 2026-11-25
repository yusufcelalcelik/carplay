package com.andrerinas.openheadunit.utils.ota

import android.os.SystemClock

/** Process-wide OTA state shared by the debug server, the install receiver and the accessibility service. */
object OtaState {
    val pending = OtaPendingWindow { SystemClock.elapsedRealtime() }
    @Volatile var lastInstallStatus: String = "yok"
    @Volatile var serviceConnected: Boolean = false
}
