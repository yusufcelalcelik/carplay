package com.andrerinas.openheadunit.utils.debug

import java.io.InputStream

class DebugResponse(val code: Int, val body: String, val type: String = "application/json; charset=utf-8")

/** Extra routes plugged into [DebugServer] (called after the PIN check). Returns null for paths it does not own. */
interface DebugExtension {
    /** [input] is positioned at the first body byte. */
    fun handle(req: DebugRequest, input: InputStream): DebugResponse?
}
