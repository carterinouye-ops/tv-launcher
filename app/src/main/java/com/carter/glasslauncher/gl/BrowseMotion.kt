package com.carter.glasslauncher.gl

import kotlin.math.min

/**
 * One vertical swipe shared by the native views and their glass: home and the streaming
 * sheet are two halves of a single tall page, so the dock and the sheet keep a fixed gap
 * and never overlap. Progress is already eased by the caller; motion here is linear in it.
 */
internal object BrowseMotion {
    /** Inset of the settled sheet from every screen edge, in dp. */
    private const val INSET = 28f
    /** Extra gap the sheet trails by at full speed, in dp: a little liquid lag, never an overlap. */
    private const val LAG = 18f

    fun homeLift(progress: Float, height: Float): Float = height * progress.coerceIn(0f, 1f)

    /** Downward offset of the sheet (and the native page riding on it) from its settled spot. */
    fun sheetOffset(progress: Float, speed: Float, density: Float, height: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return height * (1f - p) + LAG * density * speed.coerceIn(0f, 1f) * (1f - p)
    }

    fun sheet(progress: Float, speed: Float, density: Float, width: Float, height: Float, out: FloatArray) {
        val inset = INSET * density
        val offset = sheetOffset(progress, speed, density, height)
        out[0] = inset
        out[1] = inset + offset
        out[2] = width - inset
        out[3] = height - inset + offset
        // Corners soften slightly while it travels, settling to the resting 30dp. They ease in
        // off the settled sheet too: a close starts at full speed, and a jump there reshaped
        // the cached sheet on its first frame.
        val p = progress.coerceIn(0f, 1f)
        out[4] = (30f + 8f * speed.coerceIn(0f, 1f) * min(1f, (1f - p) * 8f)) * density
    }
}
