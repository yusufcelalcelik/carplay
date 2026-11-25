package com.andrerinas.openheadunit.fiorino

import android.content.Context
import android.media.AudioManager
import android.os.Build
import java.io.IOException

internal enum class VolumePath { MICRONTEK, ANDROID, NONE }

/** [step] is what the listener hears: the last command from here while it still stands, else the knob. */
internal data class VolumeStatus(
    val path: VolumePath, val step: Int?, val max: Int?, val muted: Boolean?,
    val knobStep: Int? = null, val detail: String = "",
) {
    fun toMap(): Map<String, Any?> = mapOf("path" to path.name, "step" to step, "max" to max, "muted" to muted,
        "knobStep" to knobStep, "detail" to detail)
}

internal object VolumeSteps {
    /** The step a "set / up / down" request leads to, clamped to 0..[max]; null for an unreadable request. */
    fun target(current: Int, max: Int, absolute: Int?, delta: Int?): Int? = when {
        absolute != null -> absolute.coerceIn(0, max)
        delta != null -> (current + delta).coerceIn(0, max)
        else -> null
    }

    /** One line for the log at start: which path works, the maximum, the current step and the mute state. */
    fun probeLine(path: VolumePath, max: Int?, step: Int?, muted: Boolean?, note: String): String =
        "Fiorino volume probe: path=$path max=${max ?: "?"} step=${step ?: "?"} muted=${muted ?: "?"}" +
            if (note.isEmpty()) "" else " ($note)"
}

/**
 * Master volume and mute for the debug controls: the Microntek amplifier when `carservice` answers,
 * Android's music stream otherwise. Commands from here go to the amplifier only, like the speed boost.
 */
internal class SystemVolume(context: Context) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var micro: MicrontekVolume? = null
    private var reason = ""
    private var probedAtMs = Long.MIN_VALUE
    private var commanded: Int? = null
    private var knobAtCommand: Int? = null

    @Synchronized private fun volume(): MicrontekVolume? {
        micro?.let { return it }
        val now = android.os.SystemClock.elapsedRealtime()
        if (probedAtMs != Long.MIN_VALUE && now - probedAtMs < RETRY_MS) return null
        probedAtMs = now
        return when (val p = MicrontekVolume.probe(app)) {
            is MicrontekVolume.Probe.Ok -> p.volume.also { micro = it; reason = it.describe() }
            is MicrontekVolume.Probe.Unavailable -> { reason = p.reason; null }
        }
    }

    @Synchronized fun status(): VolumeStatus {
        volume()?.let { m ->
            return try {
                val reading = m.read()
                val mute = m.muteState()
                val effective = commanded?.takeIf { knobAtCommand == reading.step } ?: reading.step
                VolumeStatus(VolumePath.MICRONTEK, effective, m.maximum, mute, reading.step, reason)
            } catch (e: Exception) {
                VolumeStatus(VolumePath.MICRONTEK, null, m.maximum, null, null, "read failed: ${e.javaClass.simpleName}")
            }
        }
        return try {
            val muted = if (Build.VERSION.SDK_INT >= 23) audio.isStreamMute(AudioManager.STREAM_MUSIC) else null
            VolumeStatus(if (audio.isVolumeFixed) VolumePath.NONE else VolumePath.ANDROID,
                audio.getStreamVolume(AudioManager.STREAM_MUSIC), audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
                muted, null, "Microntek: $reason")
        } catch (e: Exception) {
            VolumeStatus(VolumePath.NONE, null, null, null, null, "Microntek: $reason; Android: ${e.javaClass.simpleName}")
        }
    }

    /** The one-line start-up probe. */
    fun probeLine(): String {
        val s = status()
        return VolumeSteps.probeLine(s.path, s.max, s.step, s.muted, s.detail)
    }

    @Synchronized fun setStep(absolute: Int?, delta: Int?): Pair<Boolean, String> {
        val before = status()
        val max = before.max ?: return false to "ses okunamadı (${before.detail})"
        val target = VolumeSteps.target(before.step ?: 0, max, absolute, delta) ?: return false to "step veya yön gerekli"
        return try {
            val m = micro
            if (before.path == VolumePath.MICRONTEK && m != null) {
                m.write(target)
                commanded = target; knobAtCommand = before.knobStep
                true to "yükselticiye adım $target/$max (seviye ${MicrontekVolume.amplifierLevel(target, max)}) yazıldı; düğme ${before.knobStep}"
            } else if (before.path == VolumePath.ANDROID) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                true to "Android müzik sesi $target/$max"
            } else false to "ses kontrolü yok (${before.detail})"
        } catch (e: Exception) { false to "hata: ${e.javaClass.simpleName}: ${e.message}" }
    }

    @Synchronized fun setMute(on: Boolean): Pair<Boolean, String> {
        val before = status()
        return try {
            val m = micro
            if (before.path == VolumePath.MICRONTEK && m != null) {
                m.setMute(on)
                true to "sessiz ${if (on) "açık" else "kapalı"} (av_mute=$on)"
            } else if (before.path == VolumePath.ANDROID && Build.VERSION.SDK_INT >= 23) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
                true to "Android müzik sessiz ${if (on) "açık" else "kapalı"}"
            } else false to "ses kontrolü yok (${before.detail})"
        } catch (e: IOException) { false to "hata: ${e.message}" } catch (e: Exception) { false to "hata: ${e.javaClass.simpleName}: ${e.message}" }
    }

    private companion object { const val RETRY_MS = 10_000L }
}
