package com.andrerinas.openheadunit.utils

/**
 * The view mode a unit gets when nobody ever chose one, and when that default is given up.
 *
 * RK30/RK31-class boards (Rockchip RK3066/RK3188 head units) on Android 7.1 and older decode
 * H.264 in hardware and have a Mali-400: TextureView there costs an extra GPU composition pass per
 * frame for nothing, while SurfaceView hands the decoder's buffers straight to the display
 * overlay. [SystemOptimizer] keeps recommending the observable TextureView everywhere because
 * SurfaceView is a blind spot for the display-stall watchdog (issue #767); on these units the
 * default is SurfaceView anyway, with two safety nets: [shouldFallBackToTexture] when the decoder
 * never renders a frame, and a one-time "do you see the screen?" confirmation for the black-screen
 * case nothing can detect.
 *
 * Pure, so every gate is a unit test rather than a device.
 */
object ViewModeDefaultPolicy {
    const val LAST_API_FOR_SURFACE_DEFAULT = 25

    /** How long a streaming phone may produce no rendered frame before SURFACE is given up. */
    const val NO_FRAME_FALLBACK_MS = 6_000L

    fun isLowEndRockchip(hardware: String?, board: String?): Boolean {
        fun hit(s: String?): Boolean {
            val v = s?.lowercase() ?: return false
            return v.startsWith("rk30") || v.startsWith("rk31")
        }
        return hit(hardware) || hit(board)
    }

    /**
     * The view mode value (see [Settings.ViewMode]) to use. [stored] is what the user, the wizard
     * or an earlier fallback saved, or null when nothing was ever saved: a saved value always wins.
     */
    fun resolve(
        stored: Int?,
        surfaceDefaultEnabled: Boolean,
        hardware: String?,
        board: String?,
        sdkInt: Int
    ): Settings.ViewMode {
        stored?.let { Settings.ViewMode.fromInt(it)?.let { mode -> return mode } }
        val surface = surfaceDefaultEnabled && sdkInt <= LAST_API_FOR_SURFACE_DEFAULT &&
            isLowEndRockchip(hardware, board)
        return if (surface) Settings.ViewMode.SURFACE else Settings.ViewMode.TEXTURE
    }

    /**
     * Whether the SURFACE default should be given up for TextureView, persistently. Only for a
     * default nobody chose, only after the phone has been streaming into a decoder that has
     * rendered nothing for [NO_FRAME_FALLBACK_MS] since the view was built.
     */
    fun shouldFallBackToTexture(
        mode: Settings.ViewMode,
        modeIsDefault: Boolean,
        phoneStreaming: Boolean,
        anyFrameRendered: Boolean,
        sinceViewBuiltMs: Long
    ): Boolean = mode == Settings.ViewMode.SURFACE && modeIsDefault && phoneStreaming &&
        !anyFrameRendered && sinceViewBuiltMs >= NO_FRAME_FALLBACK_MS
}
