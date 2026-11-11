package com.carter.glasslauncher.gl

import kotlin.math.sin

/** Shared geometry for native glyphs and the glass: coincident lenses peel apart in a chain. */
class MusicNavigationMotion {
    val x = FloatArray(3)
    val rx = FloatArray(3) { 1f }
    val ry = FloatArray(3) { 1f }
    val icon = FloatArray(3)
    val join = FloatArray(2)
    var focusOutline = 1f
        private set

    fun update(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        // Home stays beside the pill; Settings pulls away to the right first, then Inputs
        // draws out of the Home lens behind it (the bead now rests close to the pill, so
        // the chain opens outward). All three begin at the source's full size.
        val first = LiquidMotion.smooth(.04f, .85f, p)
        val second = LiquidMotion.smooth(.20f, 1f, p)
        x[0] = 0f
        x[1] = STRIDE_DP * second
        x[2] = STRIDE_DP * (first + second)
        val pullA = tension(first)
        val pullB = tension(second)
        val releaseA = release(first)
        val releaseB = release(second)
        rx[2] = 1f + .13f * pullA - .045f * releaseA
        rx[1] = 1f + .065f * (pullA + pullB) - .025f * (releaseA + releaseB)
        rx[0] = 1f + .13f * pullB - .045f * releaseB
        for (i in 0..2) ry[i] = 1f / rx[i]
        join[0] = neck(first)
        join[1] = neck(second)
        icon[0] = 1f
        icon[1] = LiquidMotion.smooth(.53f, .90f, p)
        icon[2] = LiquidMotion.smooth(.29f, .65f, p)
        // A circular focus outline must not cut across the joined, flexing silhouette.
        focusOutline = 1f - LiquidMotion.smooth(0f, .10f, p) + LiquidMotion.smooth(.88f, 1f, p)
    }

    private fun tension(separation: Float) =
        LiquidMotion.smooth(.12f, .68f, separation) * (1f - LiquidMotion.smooth(.78f, .96f, separation))

    private fun release(separation: Float): Float {
        val t = ((separation - .90f) / .10f).coerceIn(0f, 1f)
        return sin(Math.PI * t).toFloat().let { it * it }
    }

    private fun neck(separation: Float) =
        24f * LiquidMotion.smooth(0f, .22f, separation) * (1f - LiquidMotion.smooth(.88f, 1f, separation))

    companion object {
        const val STRIDE_DP = 42f
        const val DURATION_MS = 780L
    }
}
