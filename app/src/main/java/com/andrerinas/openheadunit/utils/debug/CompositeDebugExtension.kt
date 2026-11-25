package com.andrerinas.openheadunit.utils.debug

import java.io.InputStream

/** Tries each extension in order; the first one that owns the path answers. */
class CompositeDebugExtension(private val parts: List<DebugExtension>) : DebugExtension {
    override fun handle(req: DebugRequest, input: InputStream): DebugResponse? {
        for (p in parts) p.handle(req, input)?.let { return it }
        return null
    }
}
