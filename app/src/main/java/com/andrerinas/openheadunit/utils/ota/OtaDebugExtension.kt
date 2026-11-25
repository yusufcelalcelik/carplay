package com.andrerinas.openheadunit.utils.ota

import android.content.Context
import com.andrerinas.openheadunit.utils.debug.DebugExtension
import com.andrerinas.openheadunit.utils.debug.DebugHttp
import com.andrerinas.openheadunit.utils.debug.DebugRequest
import com.andrerinas.openheadunit.utils.debug.DebugResponse
import java.io.InputStream

/** POST /ota/upload?name=x.apk (raw body), POST /ota/install[?name=&method=intent], GET /ota/status. */
class OtaDebugExtension(context: Context) : DebugExtension {
    private val app = context.applicationContext
    private val manager = OtaManager(app)

    override fun handle(req: DebugRequest, input: InputStream): DebugResponse? {
        val path = req.path.trimEnd('/')
        if (!path.startsWith("/ota/")) return null
        return when (path) {
            "/ota/status" -> DebugResponse(200, DebugHttp.Json.render(OtaManager.status(app)))
            "/ota/upload" -> post(req) { manager.upload(req.query["name"], req.headers["content-length"]?.toLongOrNull()
                .takeIf { req.headers["transfer-encoding"] == null }, input) }
            "/ota/install" -> post(req) { manager.install(req.query["name"], req.query["method"]) }
            else -> DebugResponse(404, "{\"error\":\"unknown OTA path\"}")
        }
    }

    private fun post(req: DebugRequest, block: () -> DebugResponse) =
        if (req.method != "POST") DebugResponse(405, "{\"error\":\"POST only\"}") else block()
}
