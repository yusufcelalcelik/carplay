package com.andrerinas.openheadunit.fiorino

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.provider.Settings
import java.io.IOException

/**
 * Real master volume of a Microntek/HCT head unit, the same path the unit's own volume UI
 * (MTCManager, `MicrontekServiceBase`) and the physical knob use.
 *
 * Evidence from this unit's firmware dump (px3 userdebug hct07311819):
 *  - binder service `carservice`, descriptor `android.microntek.ICarService`;
 *    `getParameters(String)` is transaction 18, `setParameters(String)` is 17 (`ICarService$Stub`).
 *  - MTCManager reads `cfg_maxvolume=` through getParameters (note the trailing `=`; this firmware's
 *    own code passes the key with it, the MTCD contract of the earlier code did not), keeps the logical
 *    knob position (0..max) in `Settings.System` key `av_volume=` (default max/2) and sends the
 *    amplifier `setParameters("av_volume=" + level)` where level is [amplifierLevel] (0..100).
 *  - Mute is `setParameters("av_mute=true|false")` and `getParameters("av_mute=")` returns "true"/"false".
 *  - The CarService (system_server) forwards every `av_` parameter to the native HAL unchanged.
 * Both key spellings are tried (with and without `=`), the `=` one first.
 */
internal class MicrontekVolume private constructor(
    private val context: Context,
    private val service: IBinder,
    val maximum: Int,
    val maxKey: String,
    val muteKey: String,
) {
    data class Reading(val step: Int, val muted: Boolean)

    sealed class Probe {
        class Ok(val volume: MicrontekVolume) : Probe()
        class Unavailable(val reason: String) : Probe()
    }

    /** The knob position as the unit stores it; the unit's own default (max/2) when never moved. */
    fun knobStep(): Int = Settings.System.getInt(context.contentResolver, VOLUME, maximum / 2).coerceIn(0, maximum)

    /** Null when the HAL gave an answer that is neither true nor false. */
    fun muteState(): Boolean? = parseBoolean(query(service, muteKey))

    fun read(): Reading = Reading(knobStep(), muteState() ?: false)

    /** Sets the amplifier only; the stored knob position stays where the user left it. */
    fun write(step: Int) {
        require(step in 0..maximum)
        val result = transact(service, SET_PARAMETER, "$VOLUME${amplifierLevel(step, maximum)}") { readInt() }
        if (result < 0) throw IOException("Microntek rejected the volume command ($result)")
    }

    fun setMute(on: Boolean) {
        val result = transact(service, SET_PARAMETER, "$MUTE_SET$on") { readInt() }
        if (result < 0) throw IOException("Microntek rejected the mute command ($result)")
    }

    fun describe(): String = "carservice maxKey='$maxKey' muteKey='$muteKey'"

    companion object {
        private const val DESCRIPTOR = "android.microntek.ICarService"
        private const val VOLUME = "av_volume="
        private const val MUTE_SET = "av_mute="
        private const val SET_PARAMETER = 17
        private const val GET_PARAMETER = 18
        internal val MAX_KEYS = listOf("cfg_maxvolume=", "cfg_maxvolume")
        internal val MUTE_KEYS = listOf("av_mute=", "av_mute")

        fun open(context: Context): MicrontekVolume? = (probe(context) as? Probe.Ok)?.volume

        /** Looks at the real service and its readable scale; sends no volume command. */
        fun probe(context: Context): Probe {
            val service = try {
                Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                    .invoke(null, "carservice") as? IBinder
            } catch (e: Exception) {
                return Probe.Unavailable("ServiceManager unavailable (${e.javaClass.simpleName})")
            } ?: return Probe.Unavailable("no binder service 'carservice'")
            val descriptor = try { service.interfaceDescriptor } catch (e: Exception) { return Probe.Unavailable("descriptor unreadable (${e.javaClass.simpleName})") }
            if (descriptor != DESCRIPTOR) return Probe.Unavailable("carservice descriptor is '$descriptor'")
            var maxKey: String? = null
            var maximum: Int? = null
            for (key in MAX_KEYS) {
                val value = try { query(service, key)?.trim()?.toIntOrNull() } catch (e: Exception) { null }
                if (value != null && value in 1..100) { maxKey = key; maximum = value; break }
            }
            if (maxKey == null || maximum == null) return Probe.Unavailable("cfg_maxvolume not readable from carservice")
            var muteKey = MUTE_KEYS.first()
            for (key in MUTE_KEYS) {
                val value = try { parseBoolean(query(service, key)) } catch (e: Exception) { null }
                if (value != null) { muteKey = key; break }
            }
            return Probe.Ok(MicrontekVolume(context.applicationContext, service, maximum, maxKey, muteKey))
        }

        internal fun parseBoolean(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
            "true", "1", "on" -> true
            "false", "0", "off" -> false
            else -> null
        }

        /** `MicrontekServiceBase.fl`: logical 0..max to the 0..100 amplifier scale. */
        internal fun amplifierLevel(step: Int, maximum: Int): Int {
            val percent = 100f * step / maximum
            return when {
                percent < 20f -> percent * 1.5f
                percent < 50f -> percent + 10f
                else -> percent * 0.8f + 20f
            }.toInt()
        }

        private fun query(service: IBinder, parameter: String): String? =
            transact(service, GET_PARAMETER, parameter) { readString() }

        private fun <T> transact(service: IBinder, code: Int, parameter: String, read: Parcel.() -> T): T {
            val request = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                request.writeInterfaceToken(DESCRIPTOR)
                request.writeString(parameter)
                if (!service.transact(code, request, reply, 0)) throw IOException("Microntek volume call unavailable")
                reply.readException()
                return reply.read()
            } finally {
                reply.recycle()
                request.recycle()
            }
        }
    }
}
