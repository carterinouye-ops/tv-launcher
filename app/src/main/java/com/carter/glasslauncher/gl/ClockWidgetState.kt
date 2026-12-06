package com.carter.glasslauncher.gl

import kotlin.math.min

/** Clock ink gathers into one spherical reservoir before that reservoir becomes the card. */
internal class ClockWidgetState {
    val targets = FloatArray(12)
    val core = FloatArray(4)

    fun begin() = Unit

    fun update(t: Float, cx: Float, cy: Float, halfWidth: Float, halfHeight: Float,
               corner: Float, density: Float) {
        val orb = min(halfHeight * .58f, 68f * density)
        val bloom = LiquidMotion.smooth(BLOOM_START, 1f, t)
        core[0] = orb + (halfWidth - orb) * bloom
        core[1] = orb + (halfHeight - orb) * bloom
        core[2] = orb + (corner - orb) * bloom
        core[3] = .001f + LiquidMotion.pulse((t / GATHER_END).coerceIn(0f, 1f)) * 16f * density
        // All source groups share one destination. No lateral receiving lobes or flat pool.
        for (i in 0..2) {
            val k = i * 4
            targets[k] = cx
            targets[k + 1] = cy
            targets[k + 2] = orb
        }
    }

    companion object {
        const val GATHER_END = .43f
        /** The card starts to bloom out of the orb (the shader uses the same value). */
        const val BLOOM_START = .56f
    }
}
