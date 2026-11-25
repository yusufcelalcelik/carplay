package com.andrerinas.openheadunit.utils.debug

import android.content.Context
import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.UsbBtDongleManager
import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.hot.BtStackLoader
import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.hot.BtStackPolicy
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ota.OtaLogic
import com.andrerinas.openheadunit.utils.ota.OtaManager
import java.io.File
import java.io.InputStream

/**
 * POST /hot/btstack (raw body: jar with classes.dex + fiorino-hot.properties) saves the archive and restarts
 * the dongle stack on it; POST /hot/btstack/reset deletes it and restarts on the built-in code; GET /hot/btstack shows the state.
 * Gated by the same switch as OTA (loading code over the network is as sensitive as installing an APK).
 */
class HotBtstackExtension(context: Context) : DebugExtension {
    private val app = context.applicationContext

    private fun json(code: Int, vararg pairs: Pair<String, Any?>) = DebugResponse(code, DebugHttp.Json.render(linkedMapOf(*pairs)))

    override fun handle(req: DebugRequest, input: InputStream): DebugResponse? {
        val path = req.path.trimEnd('/')
        if (path != "/hot/btstack" && path != "/hot/btstack/reset") return null
        if (path == "/hot/btstack" && req.method == "GET") return DebugResponse(200, DebugHttp.Json.render(BtStackLoader.status(app)))
        if (req.method != "POST") return json(405, "error" to "POST only")
        if (!OtaManager.enabled(app)) return json(403, "error" to "Hot reload kapalı (ayarlar > Teşhis > OTA güncelleme)")
        return if (path == "/hot/btstack/reset") reset() else upload(req, input)
    }

    private fun upload(req: DebugRequest, input: InputStream): DebugResponse {
        val length = req.headers["content-length"]?.toLongOrNull().takeIf { req.headers["transfer-encoding"] == null }
        OtaLogic.checkLength(length, BtStackPolicy.MAX_BYTES)?.let { return json(it.code, "error" to it.message) }
        val dir = BtStackLoader.hotDir(app).apply { mkdirs() }
        val tmp = File(dir, "btstack.jar.part")
        val received = try {
            tmp.outputStream().use { OtaLogic.receive(input, it, length!!, BtStackPolicy.MAX_BYTES) }
        } catch (e: OtaLogic.UploadException) {
            tmp.delete(); return json(e.code, "error" to (e.message ?: "upload failed"))
        } catch (e: java.io.IOException) {
            tmp.delete(); return json(400, "error" to "upload interrupted: ${e.message}")
        }
        BtStackLoader.install(app, tmp)?.let { tmp.delete(); return json(422, "error" to it) }
        AppLog.i("UsbBT: hot btstack stored ${received.bytes} B sha256=${received.sha256}; restarting the dongle stack on it")
        val restarted = UsbBtDongleManager.restartAsync(app, "hot btstack uploaded")
        return json(200, "bytes" to received.bytes, "sha256" to received.sha256, "restart" to if (restarted) "dongle stack restarting" else "no dongle running; used at next start",
            "status" to BtStackLoader.status(app))
    }

    private fun reset(): DebugResponse {
        val had = BtStackLoader.clear(app)
        AppLog.i("UsbBT: hot btstack removed (had=$had); restarting on the built-in code")
        val restarted = UsbBtDongleManager.restartAsync(app, "hot btstack reset")
        return json(200, "removed" to had, "restart" to if (restarted) "dongle stack restarting" else "no dongle running", "status" to BtStackLoader.status(app))
    }
}
