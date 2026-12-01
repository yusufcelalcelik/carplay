package com.andrerinas.openheadunit.fiorino

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.location.GpsLocationService
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Which sessions currently want speed volume; pure bookkeeping, so the first/last transitions are testable. */
internal class SpeedVolumeOwnership {
    private val owners = LinkedHashSet<String>()

    /** True when [owner] is the first one, so speed volume has to start. */
    fun acquire(owner: String): Boolean {
        val first = owners.isEmpty()
        owners.add(owner)
        return first
    }

    /** True when [owner] was the last one, so speed volume has to stop. */
    fun release(owner: String): Boolean = owners.remove(owner) && owners.isEmpty()

    fun current(): Set<String> = owners.toSet()
}

/**
 * Speed volume and the GPS feeding it used to live inside the Android Auto service only, so an iPhone on
 * CarPlay (wired or wireless) never got a boost. Every projection session now takes a share here; the
 * controller runs while at least one holds it. One controller instance for the whole process, so its
 * restore of a finished session always completes before the next session takes the volume over.
 */
internal object SpeedVolumeOwners {
    const val ANDROID_AUTO = "android-auto"
    const val CARPLAY = "carplay"

    private val ownership = SpeedVolumeOwnership()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var controller: SpeedVolumeController? = null

    @Synchronized fun acquire(context: Context, owner: String) {
        val app = context.applicationContext
        if (!ownership.acquire(owner)) {
            AppLog.i("Fiorino speed volume: $owner joined (owners=${ownership.current()})")
            return
        }
        AppLog.i("Fiorino speed volume: starting for $owner")
        val c = controller ?: SpeedVolumeController(app, App.provide(app).settings, scope).also { controller = it }
        c.start()
        runCatching { app.startService(GpsLocationService.intent(app)) }
            .onFailure { AppLog.w("Fiorino speed volume: GPS service could not start: ${it.message}") }
    }

    @Synchronized fun release(context: Context, owner: String) {
        val app = context.applicationContext
        if (!ownership.release(owner)) {
            if (ownership.current().isNotEmpty()) AppLog.i("Fiorino speed volume: $owner left (owners=${ownership.current()})")
            return
        }
        AppLog.i("Fiorino speed volume: stopping, $owner was the last session")
        controller?.stop()
        runCatching { app.stopService(GpsLocationService.intent(app)) }
    }
}
