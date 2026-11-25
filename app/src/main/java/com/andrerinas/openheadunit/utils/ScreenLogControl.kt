package com.andrerinas.openheadunit.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings

/** The "Ekranda log göster" switch: keeps the ring recording and shows or hides the overlay. */
object ScreenLogControl {
    private var holdsRing = false

    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < 23 || AndroidSettings.canDrawOverlays(context)

    @Synchronized
    fun apply(context: Context, settings: Settings) {
        val app = context.applicationContext
        if (settings.fiorinoScreenLog) {
            if (!holdsRing) { LogRing.acquire(); holdsRing = true }
            if (canDrawOverlays(app)) ScreenLogOverlay.show(app) else ScreenLogOverlay.hide()
        } else {
            if (holdsRing) { LogRing.release(); holdsRing = false }
            ScreenLogOverlay.hide()
        }
    }

    /** @return a message for the caller to show or report. */
    fun openScreen(context: Context): String {
        return try {
            context.startActivity(Intent(context, ScreenLogActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "log ekranı açıldı"
        } catch (e: Exception) { "log ekranı açılamadı: ${e.message}" }
    }

    fun openOverlayPermission(context: Context): String {
        if (canDrawOverlays(context)) return "izin zaten verilmiş"
        return try {
            context.startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "yer paylaşımı izni ekranı açıldı"
        } catch (e: Exception) { "bu teyp izin ekranını sunmuyor: ${e.javaClass.simpleName}" }
    }
}
