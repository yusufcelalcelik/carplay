package com.andrerinas.openheadunit.utils

import android.content.Context
import android.widget.Toast
import com.andrerinas.openheadunit.App

/**
 * The one seam every toast goes through. Connection, disconnect and mode-switch status takes the
 * default and obeys the setting, which is what its description promises; pass [force] for anything
 * that must arrive whatever the setting says, meaning a failure, a refusal, or a confirmation
 * outside the connection flow. A null context skips: a toast is never worth a crash.
 */
object ToastUtils {
    @JvmStatic
    fun showToast(context: Context?, text: String, duration: Int = Toast.LENGTH_SHORT, force: Boolean = false) {
        if (context == null) return
        if (force || isToastEnabled(context)) {
            safeShow(Toast.makeText(context, text, duration))
        }
    }

    @JvmStatic
    fun showToast(context: Context?, resId: Int, duration: Int = Toast.LENGTH_SHORT, force: Boolean = false) {
        if (context == null) return
        if (force || isToastEnabled(context)) {
            safeShow(Toast.makeText(context, resId, duration))
        }
    }

    /**
     * Android 7.1 (API 25) crashes the whole app with BadTokenException when a toast's window token
     * expires before Toast.TN gets to show it (main thread busy > toast duration — common on the
     * PX3 at startup). Wrap TN's handler so that one case is swallowed; other API levels are fine.
     */
    @JvmStatic
    fun safeShow(toast: Toast) {
        if (android.os.Build.VERSION.SDK_INT == 25) {
            try {
                val tnField = Toast::class.java.getDeclaredField("mTN").apply { isAccessible = true }
                val tn = tnField.get(toast)
                val hField = tn.javaClass.getDeclaredField("mHandler").apply { isAccessible = true }
                val original = hField.get(tn) as android.os.Handler
                hField.set(tn, object : android.os.Handler(original.looper) {
                    override fun dispatchMessage(msg: android.os.Message) {
                        try { original.dispatchMessage(msg) }
                        catch (e: android.view.WindowManager.BadTokenException) {
                            AppLog.w("Toast skipped (expired window token on API 25)")
                        }
                    }
                })
            } catch (_: Throwable) { /* reflection unavailable: show as is */ }
        }
        toast.show()
    }

    private fun isToastEnabled(context: Context): Boolean {
        return try {
            App.provide(context).settings.showToastMessages
        } catch (_: Exception) {
            true
        }
    }
}
