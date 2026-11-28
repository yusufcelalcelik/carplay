package com.yusufcelik.carplaylab

import android.util.Log

/**
 * One place for CarPlay lines. They always reach logcat; the host app may install [sink] so the same
 * lines also land in its own log (on-device log screen, debug server /logs/tail).
 */
object CarPlayLog {
    const val TAG = "FiorinoCarPlay"
    @Volatile var sink: ((priority: Int, message: String) -> Unit)? = null

    fun i(message: String) = emit(Log.INFO, message)
    fun w(message: String) = emit(Log.WARN, message)
    fun e(message: String) = emit(Log.ERROR, message)

    private fun emit(priority: Int, message: String) {
        try { Log.println(priority, TAG, message) } catch (_: RuntimeException) { /* plain JVM test */ }
        try { sink?.invoke(priority, message) } catch (_: Exception) { /* logging must never break a session */ }
    }
}
