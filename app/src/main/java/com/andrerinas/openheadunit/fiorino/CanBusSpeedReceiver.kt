package com.andrerinas.openheadunit.fiorino

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Listens (only) to the speed broadcast of the Microntek CAN-bus decoder (MTCCanbus). The decoder
 * sends it only when a CAN box is fitted and configured; nothing is ever sent back to it.
 */
internal class CanBusSpeedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val raw = intent.getStringExtra(EXTRA) ?: intent.extras?.get(EXTRA)?.toString()
        CanSpeedParser.parse(raw)?.let(VehicleSpeed::updateFromCan)
    }

    companion object {
        const val ACTION = "com.microntek.canbus.speed"
        const val EXTRA = "speed"

        fun register(context: Context): CanBusSpeedReceiver? = try {
            CanBusSpeedReceiver().also { context.registerReceiver(it, IntentFilter(ACTION)) }
        } catch (e: Exception) {
            AppLog.w("VehicleSpeed: CAN-bus speed listener unavailable (${e.javaClass.simpleName})")
            null
        }

        fun unregister(context: Context, receiver: CanBusSpeedReceiver?) {
            if (receiver != null) runCatching { context.unregisterReceiver(receiver) }
        }
    }
}
