package com.carter.glasslauncher.gl

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.pow
import kotlin.math.sqrt

/** Calibrated convex section plus a narrow mirrored lip, not an outer-edge-zero ripple. */
internal object GlassOptics {
    const val SIZE = 512
    const val DISPLACEMENT_SCALE = 2f
    private const val INDEX = 1.5
    private const val BASE = .51
    private const val RISE = 1.15
    private const val MIRROR_DEPTH = 1.05
    private const val MIRROR_WIDTH = .02

    /** RGBA: normalized ray displacement, surface cos/sin, Schlick reflectance. */
    fun table(): FloatBuffer = ByteBuffer.allocateDirect(SIZE * 4 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        val eta = 1.0 / INDEX
        val f0 = ((INDEX - 1.0) / (INDEX + 1.0)).pow(2)
        for (i in 0 until SIZE) {
            // Broaden the middle of the bevel without moving its flat-end join.
            // The display profile is art-directed, rather than a literal glass slab.
            val t = (i.toDouble() / (SIZE - 1)).pow(1.65)
            val u = 1.0 - t
            val volume = (1.0 - u.pow(4)).coerceAtLeast(1e-12)
            val height = volume.pow(.25)
            val slope = RISE * u.pow(3) / volume.pow(.75)
            val cos = 1.0 / sqrt(1.0 + slope * slope)
            val sin = sqrt((1.0 - cos * cos).coerceAtLeast(0.0))
            val k = sqrt(1.0 - eta * eta * sin * sin) - eta * cos
            val transmitted = (BASE + RISE * height) * k * sin / (eta + k * cos)
            val m = (1.0 - t / MIRROR_WIDTH).coerceIn(0.0, 1.0)
            val mirror = m * m * m * (m * (m * 6.0 - 15.0) + 10.0)
            val displacement = transmitted * (1.0 - mirror) + (MIRROR_DEPTH - t).coerceAtLeast(0.0) * mirror
            for (v in doubleArrayOf(displacement / DISPLACEMENT_SCALE, cos, sin,
                f0 + (1.0 - f0) * (1.0 - cos).pow(5))) {
                put(v.coerceIn(0.0, 1.0).toFloat())
            }
        }
        rewind()
    }
}
