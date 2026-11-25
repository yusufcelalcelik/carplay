package com.andrerinas.openheadunit.utils.ota

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.andrerinas.openheadunit.utils.AppLog

/** Gets the PackageInstaller session result: shows the system confirmation, records failures. */
class OtaInstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                OtaState.lastInstallStatus = "onay bekliyor"
                AppLog.i("OTA: system confirmation requested")
                try { if (confirm != null) context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (e: Exception) { AppLog.w("OTA: could not open the confirmation: ${e.message}") }
            }
            PackageInstaller.STATUS_SUCCESS -> { OtaState.lastInstallStatus = "başarılı"; OtaState.pending.clear(); AppLog.i("OTA: install success") }
            else -> { OtaState.lastInstallStatus = "hata $status: $message"; OtaState.pending.clear(); AppLog.w("OTA: install status $status $message") }
        }
    }
}
