package com.carter.glasslauncher.gl

/**
 * Immutable path shared by UI highlights and the independently paced GL surface.
 *
 * The Home selector glides to the pill's trailing wall and melts into it like water
 * (thinning against the wall while spreading along it, its highlight dissolving).
 * The glass then gathers a lens at the end cap and pulls the Home bead out with the
 * same spring physics as the paused-music ball, mirrored: the pill end holds on
 * through a fat neck, thins under the tension, lets go, and recoils. The bead rests
 * [PausedMusicMotion.GAP_DP] from the pill, the same as the music ball on the left.
 * The return plays the same path backwards, so the selector condenses out of the wall.
 */
class MusicPath(
    private val originX: Float, private val originRx: Float, private val originRy: Float,
    private val hostRight: Float, private val centreY: Float, private val targetX: Float,
    private val radius: Float
) {
    private val flatRx = radius * .22f
    private val inset = radius * .12f
    /** Where the melted selector pooled; the bead lens forms here, so it only ever moves outward. */
    private val wall = hostRight - inset - flatRx
    val returnDurationMs = OUTWARD_DURATION_MS

    fun frame(progress: Float, @Suppress("UNUSED_PARAMETER") returning: Boolean = false): MusicGlassFrame {
        val p = progress.coerceIn(0f, 1f)
        if (p < DISSOLVE) {
            // Glide until it meets the wall (~70%), then flatten against it and spread
            // along it as it soaks in, its right edge staying on the wall.
            val t = p / DISSOLVE
            val melt = smooth((t - .5f) / .5f)
            val rx = originRx + (flatRx - originRx) * melt
            val ry = originRy + (radius * .92f - originRy) * melt
            val x = originX + (hostRight - inset - rx - originX) * smooth(t / .7f)
            return MusicGlassFrame(true, x, centreY, rx, ry, 0f, false, p)
        }
        if (p < INNER) {
            val g = smooth((p - DISSOLVE) / (INNER - DISSOLVE))
            val from = hostRight - inset - flatRx
            return MusicGlassFrame(true, from + (wall - from) * g, centreY,
                flatRx + (radius - flatRx) * g, radius * .92f + radius * .08f * g,
                radius * 2.4f * g, false, p)
        }
        val u = (p - INNER) / (1f - INNER)
        val attached = PausedMusicMotion.attachedAt(u)
        return MusicGlassFrame(attached, wall + (targetX - wall) * PausedMusicMotion.ballAt(u), centreY,
            radius, radius, radius * 2.4f * PausedMusicMotion.neckAt(u), !attached, p,
            PausedMusicMotion.squishAt(u))
    }

    /** The selector's own highlight, dissolving as it melts into the wall. */
    fun selectorAt(p: Float): Float = if (p <= 0f) 0f else 1f - smooth((p / DISSOLVE - .62f) / .38f)

    companion object {
        const val OUTWARD_DURATION_MS = 1550L
        /** Share spent gliding to the wall and melting into it. */
        const val DISSOLVE = .32f
        /** End of the inside-the-pill portion; the post-gather physics keeps the ball's own timing. */
        val INNER = 1f - PausedMusicMotion.DURATION_MS * PausedMusicMotion.PULL_SHARE / OUTWARD_DURATION_MS
        /** Share of the trip the bead stays attached by its neck after leaving the wall. */
        val NECK: Float by lazy {
            var u = 0f
            while (u < 1f && PausedMusicMotion.attachedAt(u)) u += .001f
            u * (1f - INNER)
        }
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
