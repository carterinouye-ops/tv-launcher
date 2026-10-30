package com.carter.glasslauncher.gl

import kotlin.math.PI
import kotlin.math.sin

/** Immutable path shared by UI highlights and the independently paced GL surface. */
class MusicPath(
    private val originX: Float, private val originRx: Float, private val originRy: Float,
    private val hostRight: Float, private val centreY: Float, private val targetX: Float,
    private val radius: Float
) {
    private val wall = hostRight - radius * .72f
    private val velocity = minOf(radius * 32f, maxOf(0f, wall - originX) * 2.5f / INNER)
    private val flightDistance = maxOf(1f, targetX - wall)
    private val totalDistance = maxOf(1f, targetX - originX)
    // Extend the inside-pill portion instead of squeezing it into22% of the return trip.
    val returnDurationMs = ((1208f * .78f * totalDistance / flightDistance + 54f) / 1.1f)
        .toLong().coerceAtLeast(905L)

    fun frame(progress: Float, returning: Boolean = false): MusicGlassFrame {
        val p = if (returning) returnPhase(progress) else {
            // A slightly longer70ms give, spread gently so it never snaps to a stop.
            val lag = HESITATION_MS / OUTWARD_DURATION_MS
            progress - lag * smooth((progress - INNER) / .16f) +
                lag * smooth((progress - INNER - .16f) / (1f - INNER - .16f))
        }
        return atPhase(p)
    }

    private fun returnPhase(progress: Float): Float {
        if (progress >= 1f) return 1f
        if (progress <= 0f) return 0f
        val elapsed = 1f - progress
        val effectiveCrossing = .05f + .90f * flightDistance / totalDistance
        val crossing = ((effectiveCrossing * (returnDurationMs - HESITATION_MS) + HESITATION_MS * .5f) / returnDurationMs)
            .coerceIn(.15f, .85f)
        // Spend70ms on the hesitation rather than making up time by accelerating
        // inside the pill. The cruise speed before and after the neck is identical.
        val clock = (elapsed * returnDurationMs -
            HESITATION_MS * smooth((elapsed - crossing + .08f) / .16f)) / (returnDurationMs - HESITATION_MS)
        val desired = targetX - totalDistance * cruise(clock)
        // Reparameterize the same silhouette by distance, so crossing the main pill
        // cannot accelerate the return. Twelve steps keep position error below0.2px.
        var low = if (desired <= wall) 0f else INNER
        var high = if (desired <= wall) INNER else 1f
        repeat(12) {
            val mid = (low + high) * .5f
            if (position(mid) < desired) low = mid else high = mid
        }
        return (low + high) * .5f
    }

    /** Gentle start/stop with a single constant cruise speed across the pill boundary. */
    private fun cruise(t: Float): Float {
        val p = t.coerceIn(0f, 1f)
        if (p > .9f) return 1f - cruise(1f - p)
        if (p >= .1f) return (p - .05f) / .9f
        val z = p / .1f
        return .1f * (z * z * z - .5f * z * z * z * z) / .9f
    }

    private fun position(p: Float): Float = if (p < INNER)
        travel(originX, wall, (p / INNER).coerceIn(0f, 1f), 0f, velocity * INNER)
    else travel(wall, targetX, ((p - INNER) / (1f - INNER)).coerceIn(0f, 1f), velocity * (1f - INNER), 0f)

    private fun atPhase(p: Float): MusicGlassFrame {
        val rx: Float; val ry: Float
        if (p < INNER) {
            val eased = smooth(p / INNER)
            rx = originRx + (radius * .80f - originRx) * eased
            ry = originRy + (radius * .82f - originRy) * eased
        } else {
            val eased = smooth((p - INNER) / (1f - INNER))
            val stretch = sin(smooth((p - INNER) / NECK) * PI).toFloat().let { it * it }
            // Pull a longer, narrower water bead before the existing separation point.
            // Pop on release, the way Liquid Glass snaps apart: the bead overshoots,
            // then jiggles wide-tall-wide and settles (squash/stretch keeps its volume).
            val pop = popAt(p)
            rx = radius * (.80f + .20f * eased + .55f * stretch) * (1f + .30f * pop)
            ry = radius * (.82f + .18f * eased - .10f * stretch) * (1f - .24f * pop)
        }
        return MusicGlassFrame(p >= INNER && p < INNER + NECK, position(p), centreY, rx, ry,
            radius * (1.4f + (.01f - 1.4f) * smooth((p - INNER) / NECK)), p >= INNER + NECK, p)
    }

    /** Damped spring after the neck snaps: +1 right at release, swinging and fading out. */
    fun popAt(p: Float): Float {
        val u = (p - INNER - NECK) / POP
        if (u <= 0f || u >= 1f) return 0f
        val decay = (1f - u) * (1f - u)
        return kotlin.math.cos(u * PI * 3.0).toFloat() * decay
    }

    private fun travel(a: Float, b: Float, t: Float, v0: Float, v1: Float): Float {
        val t2 = t * t; val t3 = t2 * t; val t4 = t3 * t; val t5 = t4 * t
        return a + (b - a) * (10f * t3 - 15f * t4 + 6f * t5) +
            v0 * (t - 6f * t3 + 8f * t4 - 3f * t5) + v1 * (-4f * t3 + 7f * t4 - 3f * t5)
    }

    companion object {
        const val OUTWARD_DURATION_MS = 1450L
        /** Share of the outward trip spent gliding inside the main pill (was .22: read as a jump). */
        const val INNER = .36f
        /** Share spent stretching the liquid neck as the bead leaves the pill. */
        const val NECK = .12f
        /** Share of the trip the release pop and the pill's recoil take to settle. */
        const val POP = .26f
        private const val HESITATION_MS = 70f
    }

    private fun smooth(value: Float): Float {
        val t = value.coerceIn(0f, 1f)
        return t * t * t * (t * (t * 6f - 15f) + 10f)
    }
}

class MusicFlight(val path: MusicPath, val from: Float, val to: Float, val started: Long, val duration: Long) {
    fun progressAt(now: Long): Float = from + (to - from) *
        ((now - started).toDouble() / duration.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)
}
