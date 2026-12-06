package com.carter.glasslauncher.gl

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** One UI/GL pose: the colored light pinches out of the pill's leading edge. */
data class PausedMusicFrame(
    val visible: Boolean = false, val connected: Boolean = false,
    val x: Float = 0f, val y: Float = 0f, val rx: Float = 0f, val ry: Float = 0f,
    val join: Float = 0f, val glow: Float = 0f, val transfer: Float = 0f,
    val primary: Int = 0, val secondary: Int = 0, val tertiary: Int = 0,
    val squish: Float = 0f, val selector: Float = 0f
)

/**
 * Apple-style spring, parameterized like SwiftUI's `.spring(duration:bounce:)`:
 * `duration` is the perceptual period, `bounce` 0 is critically damped and
 * positive values overshoot (0.15 snappy, 0.3 bouncy).
 */
class Spring(duration: Float, bounce: Float) {
    val omega = 2f * PI.toFloat() / duration
    val zeta = if (bounce >= 0f) 1f - bounce else 1f / (1f + bounce)
    /** Acceleration toward [target] for the current position and velocity. */
    fun accel(target: Float, x: Float, v: Float) = omega * omega * (target - x) - 2f * zeta * omega * v
    /** Closed-form step response from 0 at rest to 1, [t] in seconds. */
    fun step(t: Float): Float {
        if (t <= 0f) return 0f
        if (zeta >= 1f) return 1f - exp(-omega * t) * (1f + omega * t)
        val wd = omega * sqrt(1f - zeta * zeta)
        return 1f - exp(-zeta * omega * t) * (cos(wd * t) + zeta * omega / wd * sin(wd * t))
    }
}

object PausedMusicMotion {
    const val DURATION_MS = 1100L
    const val EXPAND_MS = 520L
    const val COLLAPSE_MS = 340L
    const val GAP_DP = 10f
    const val DIAMETER_DP = 32f
    const val EXPANDED_WIDTH_DP = 112f
    const val EXPANDED_HEIGHT_DP = 40f
    /** Dynamic Island grows with a small overshoot and retracts without one. */
    val OPEN = Spring(.42f, .24f)
    val CLOSE = Spring(.30f, 0f)
    private const val GATHER = .22f
    /** Ball travel (0 = at the pill wall, 1 = resting) where its edge clears the pill and the neck takes load. */
    private const val CONTACT = .55f
    /** Travel at which the stretched neck lets go. */
    private const val SNAP = .9f
    /** Peak vertical compression of the pill end while it holds on. */
    const val PEAK_SQUISH = .09f
    /** How far the pill end reaches after the ball, as a fraction of the pill's half-height at peak tension. */
    const val GRAB = .30f

    fun smooth(value: Float): Float {
        val p = value.coerceIn(0f, 1f)
        return p*p*p*(p*(p*6f-15f)+10f)
    }

    /**
     * The detach is simulated once, in normalized units, so every frame is a pure
     * function of progress (reversible, geometry-independent). The ball is pulled
     * out by a spring; once its edge clears the pill ([CONTACT]) the neck takes load
     * and the pill end holds on — reaching after the ball and thinning under the
     * tension — while viscous drag makes the tug slow and gooey. At [SNAP] the neck
     * lets go: the ball springs to rest with a small overshoot and the pill end
     * recoils on its own spring. The selector is a softer body inside the glass
     * that follows the glass late.
     */
    private const val STEPS = 1100
    private val ball = FloatArray(STEPS + 1)
    private val neck = FloatArray(STEPS + 1)
    private val glass = FloatArray(STEPS + 1)
    private val lens = FloatArray(STEPS + 1)
    private val attached = BooleanArray(STEPS + 1)
    init {
        val pull = Spring(.50f, .25f)
        val tether = .18f * pull.omega * pull.omega
        val viscosity = .8f * pull.omega
        val release = Spring(.40f, .35f)
        val skin = Spring(.24f, .35f)
        val follower = Spring(.16f, .30f)
        val dt = DURATION_MS / 1000f / STEPS
        var b = 0f; var bv = 0f; var s = 0f; var sv = 0f; var l = 0f; var lv = 0f
        var connected = true; var brokeAt = 0f
        for (i in 0..STEPS) {
            val p = i.toFloat() / STEPS
            val t = p * DURATION_MS / 1000f
            val stretch = (b - CONTACT).coerceAtLeast(0f)
            val tension = if (connected && p > GATHER) (stretch / (SNAP - CONTACT)).coerceIn(0f, 1f) else 0f
            if (p > GATHER) {
                bv += (if (connected) pull.accel(1f, b, bv) - tether * stretch - (if (stretch > 0f) viscosity * bv else 0f)
                    else release.accel(1f, b, bv)) * dt
                b += bv * dt
                if (connected && b >= SNAP) { connected = false; brokeAt = t }
            }
            sv += skin.accel(tension, s, sv) * dt; s += sv * dt
            lv += follower.accel(s, l, lv) * dt; l += lv * dt
            // Settle exactly on the resting pose so the endpoints stay fixed-size.
            val rest = smooth((p - .9f) / .1f)
            ball[i] = b + (1f - b) * rest
            neck[i] = if (connected) 1f - .45f * tension * tension else exp(-(t - brokeAt) / .06f)
            glass[i] = PEAK_SQUISH * s.coerceAtLeast(0f) * (1f - rest)
            lens[i] = PEAK_SQUISH * l.coerceAtLeast(-.1f) * (1f - rest)
            attached[i] = connected
        }
    }
    private fun sample(table: FloatArray, p: Float): Float {
        val f = p.coerceIn(0f, 1f) * STEPS
        val i = f.toInt().coerceAtMost(STEPS - 1)
        return table[i] + (table[i + 1] - table[i]) * (f - i)
    }

    /** Post-gather share of the eject, where the pull/hold/snap physics happens. */
    const val PULL_SHARE = 1f - GATHER
    /** Pull-out physics at [u] in 0..1 of the post-gather share, for the mirrored Home bead. */
    fun ballAt(u: Float) = sample(ball, GATHER + u * PULL_SHARE)
    fun neckAt(u: Float) = sample(neck, GATHER + u * PULL_SHARE)
    fun squishAt(u: Float) = sample(glass, GATHER + u * PULL_SHARE)
    fun attachedAt(u: Float) = attached[((GATHER + u.coerceIn(0f, 1f) * PULL_SHARE) * STEPS).toInt()]

    /** [opening] is the spring-shaped expansion (may overshoot 1 briefly). */
    fun frame(left: Float, top: Float, right: Float, bottom: Float, density: Float,
        progress: Float, opening: Float, colors: MusicWaveFrame): PausedMusicFrame {
        val p = progress.coerceIn(0f,1f)
        if (p <= 0f) return PausedMusicFrame()
        val radius = (bottom-top)*.5f
        val gather = smooth(p/GATHER)
        val depart = sample(ball, p)
        val wall = left+radius*.65f
        val target = left-GAP_DP*density-radius
        val x = (left+right)*.5f+(wall-(left+right)*.5f)*gather+(target-wall)*depart
        val open = opening.coerceAtLeast(0f)*smooth((p-.86f)/.14f)
        val rx = ((right-left)*.5f+(radius-(right-left)*.5f)*gather)
        val ry = ((bottom-top)*.5f+(radius-(bottom-top)*.5f)*gather)
        val expandedRx = EXPANDED_WIDTH_DP*.5f*density
        return PausedMusicFrame(true, attached[(p*STEPS).toInt()],
            x-(expandedRx-radius)*open,(top+bottom)*.5f,
            rx+(expandedRx-radius)*open,ry+(EXPANDED_HEIGHT_DP*.5f*density-radius)*open,
            radius*2.4f*smooth((p-.18f)/.18f)*sample(neck, p),smooth(p/GATHER),p,
            colors.color,colors.secondary,colors.tertiary,
            sample(glass, p), sample(lens, p))
    }
}
