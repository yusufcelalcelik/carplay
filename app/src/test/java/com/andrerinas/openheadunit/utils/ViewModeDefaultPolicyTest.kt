package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.utils.Settings.ViewMode
import org.junit.Assert.*
import org.junit.Test

class ViewModeDefaultPolicyTest {
    private fun resolve(stored: Int? = null, enabled: Boolean = true, hw: String? = "rk30board",
                        board: String? = "rk30sdk", sdk: Int = 25) =
        ViewModeDefaultPolicy.resolve(stored, enabled, hw, board, sdk)

    @Test fun `rk30 and rk31 boards are recognised, others are not`() {
        assertTrue(ViewModeDefaultPolicy.isLowEndRockchip("rk30board", "rk30sdk"))
        assertTrue(ViewModeDefaultPolicy.isLowEndRockchip("RK31board", null))
        assertTrue(ViewModeDefaultPolicy.isLowEndRockchip(null, "rk3188"))
        assertFalse(ViewModeDefaultPolicy.isLowEndRockchip("rk3399", "rk3399"))
        assertFalse(ViewModeDefaultPolicy.isLowEndRockchip("qcom", "msm8996"))
        assertFalse(ViewModeDefaultPolicy.isLowEndRockchip(null, null))
    }

    @Test fun `nothing saved on an rk30 unit at API 25 gives SurfaceView`() {
        assertEquals(ViewMode.SURFACE, resolve())
        assertEquals(ViewMode.SURFACE, resolve(sdk = 19))
    }

    @Test fun `any saved choice wins, including TextureView`() {
        assertEquals(ViewMode.TEXTURE, resolve(stored = 1))
        assertEquals(ViewMode.GLES, resolve(stored = 2))
        assertEquals(ViewMode.SURFACE, resolve(stored = 0, hw = "qcom", board = "x"))
    }

    @Test fun `other units, newer Android and the off switch keep TextureView`() {
        assertEquals(ViewMode.TEXTURE, resolve(hw = "qcom", board = "msm"))
        assertEquals(ViewMode.TEXTURE, resolve(sdk = 26))
        assertEquals(ViewMode.TEXTURE, resolve(enabled = false))
    }

    @Test fun `an unknown stored value falls back to the device default`() {
        assertEquals(ViewMode.SURFACE, resolve(stored = 99))
    }

    @Test fun `fallback needs SURFACE, an unchosen default, streaming, no frame and the window`() {
        fun f(mode: ViewMode = ViewMode.SURFACE, def: Boolean = true, stream: Boolean = true,
              rendered: Boolean = false, ms: Long = 6_000) =
            ViewModeDefaultPolicy.shouldFallBackToTexture(mode, def, stream, rendered, ms)
        assertTrue(f())
        assertFalse(f(mode = ViewMode.TEXTURE))
        assertFalse(f(def = false))
        assertFalse(f(stream = false))
        assertFalse(f(rendered = true))
        assertFalse(f(ms = 5_999))
    }
}
