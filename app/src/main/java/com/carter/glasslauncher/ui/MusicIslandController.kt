package com.carter.glasslauncher.ui

import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.graphics.RectF
import android.opengl.GLSurfaceView
import android.view.KeyEvent
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.view.doOnLayout
import com.carter.glasslauncher.gl.MusicPath
import com.carter.glasslauncher.gl.MusicFlight
import com.carter.glasslauncher.gl.MusicGlassFrame
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.view.MusicDotView
import com.carter.glasslauncher.ui.view.MusicDropletOverlay
import com.carter.glasslauncher.ui.view.SegmentedNav

/** Navigation leaves as a Home bead, revealing music in the main pill. Reverses on pause. */
class MusicIslandController(
    private val root: View,
    private val nav: SegmentedNav,
    private val dot: MusicDotView,
    private val overlay: MusicDropletOverlay,
    private val renderer: GlassRenderer,
    private val surface: GLSurfaceView,
    private val openPlayer: (String) -> Unit
) {
    private val origin = RectF()
    private val host = RectF()
    private val target = RectF()
    private val location = IntArray(2)
    private val rootLocation = IntArray(2)
    private var progress = 0f
    private var presentationProgress = 0f
    private var outward = false
    private var animator: ValueAnimator? = null
    private var playing: MusicPlaybackObserver.Playing? = null
    private var currentPackage: String? = null
    private var navigationOverride = false
    private var playerActive = false
    private var path: MusicPath? = null
    private val density get() = root.resources.displayMetrics.density

    init {
        // Keep the nav outside the backdrop cache throughout its lifetime. Its PNG is
        // tiny; this avoids full-screen cache rebuilds at liquid attach/detach boundaries.
        renderer.panels[0].dynamic = true
        renderer.panels[3].dynamic = true
        dot.setOnClickListener {
            navigationOverride = true
            present()
            nav.focusSelected()
        }
        nav.onWaveFrame = { energy, time, color, secondary, amount, bass, vocalPulse, bassPulse ->
            renderer.musicWave = com.carter.glasslauncher.gl.MusicWaveFrame(energy, time, color, amount, secondary, bass,
                vocalPulse, bassPulse)
            surface.requestRender()
        }
        nav.onMusicChosen = { currentPackage?.let(openPlayer) }
        dot.setOnKeyListener { _, key, event ->
            if (event.action == KeyEvent.ACTION_DOWN && key in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN)) {
                nav.focusPrimary(); true
            } else false
        }
        nav.onSegmentRight = { if (dot.isFocusable && dot.visibility == View.VISIBLE) dot.requestFocus() else false }
    }

    fun onMusicChanged(state: MusicPlaybackObserver.Playing?) {
        playing = state
        if (state != null) {
            currentPackage = state.packageName
            nav.setNowPlaying(state.title, state.artist, state.artwork)
        }
        if (playerActive) { present(); return }
        val active = state?.isPlaying == true
        if (nav.width == 0 || root.width == 0) {
            root.doOnLayout { onMusicChanged(playing) }
            return
        }
        if (active == outward) return
        outward = active
        animator?.cancel()
        measure()
        if (!active && dot.hasFocus()) {
            navigationOverride = true
            present()
            nav.focusSelected()
        }
        dot.isFocusable = false
        dot.visibility = View.VISIBLE
        if (!ValueAnimator.areAnimatorsEnabled()) {
            renderer.musicFlight = null
            surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            progress = if (active) 1f else 0f
            render()
            return
        }
        val end = if (active) 1f else 0f
        val fullDuration = if (active) MusicPath.OUTWARD_DURATION_MS else path!!.returnDurationMs
        val durationMs = (fullDuration * kotlin.math.abs(end - progress)).toLong().coerceAtLeast(180L)
        val durationScale = android.provider.Settings.Global.getFloat(root.context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val flight = MusicFlight(path!!, progress, end, System.nanoTime(),
            (durationMs * durationScale * 1_000_000L).toLong())
        renderer.musicFlight = flight
        // One GL frame per display frame (render() requests it). Continuous rendering ran
        // the glass as fast as the GPU allowed and starved the UI layer that draws the
        // selector's highlight and the music text, which froze for up to 650 ms.
        animator = ValueAnimator.ofFloat(progress, end).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { progress = flight.progressAt(System.nanoTime()); render() }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    progress = end
                    render()
                    renderer.musicFlight = null
                    surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                    surface.requestRender()
                }
            })
            start()
        }
    }

    private fun measure() {
        root.getLocationInWindow(rootLocation)
        nav.getLocationInWindow(location)
        host.set((location[0] - rootLocation[0]).toFloat(), (location[1] - rootLocation[1]).toFloat(),
            (location[0] - rootLocation[0] + nav.width).toFloat(), (location[1] - rootLocation[1] + nav.height).toFloat())
        nav.selectionBounds(origin)
        origin.offset(host.left, host.top)
        // The dot is GONE initially, so derive its keyline from the nav's parent.
        val parent = dot.parent as View
        parent.getLocationInWindow(location)
        val size = 32f * density
        target.set(location[0] - rootLocation[0] + parent.width - size,
            host.centerY() - size * .5f, location[0] - rootLocation[0] + parent.width.toFloat(), host.centerY() + size * .5f)
        path = MusicPath(origin.centerX(), origin.width() * .5f, origin.height() * .5f,
            host.right, host.centerY(), target.centerX(), size * .5f)
    }

    private fun render() {
        val frame = path?.frame(progress, returning = !outward) ?: return
        val p = frame.phase
        presentationProgress = p
        renderer.musicFrame = frame
        val previousStrength = overlay.strength
        // Hand the highlight to the glass only once the bead is pushing out through the
        // pill's edge (the neck); fading earlier left the selector invisible for a moment.
        overlay.strength = if (p <= 0f) 0f else 1f - smooth((p - (MusicPath.INNER + .015f)) / .06f)
        if (overlay.strength > 0f || previousStrength > 0f) {
            overlay.drop.set(frame.x - frame.rx, frame.y - frame.ry, frame.x + frame.rx, frame.y + frame.ry)
            overlay.invalidate()
        }
        present()
        // ValueAnimator emits its zero frame synchronously; later frames must restore visibility.
        dot.visibility = if (p > 0f) View.VISIBLE else View.GONE
        // Reveal Home only once the travelling glass covers its final icon position.
        dot.alpha = smooth((p - .94f) / .06f)
        dot.isFocusable = p >= .999f && outward
        if (p <= 0f) {
            dot.visibility = View.GONE
            overlay.strength = 0f
            overlay.invalidate()
            if (!outward) { currentPackage = null; navigationOverride = false }
        }
        surface.requestRender()
    }

    private fun present() = nav.setMusicPresentation(presentationProgress, navigationOverride, playing?.isPlaying == true)

    fun setPlayerActive(active: Boolean) {
        playerActive = active
        if (!active) onMusicChanged(playing)
    }

    fun closeNavigation(): Boolean {
        if (!navigationOverride || !outward) return false
        navigationOverride = false
        present()
        return true
    }

    fun onDockFocus() {
        if (navigationOverride && outward) { navigationOverride = false; present() }
    }

    fun stop() {
        animator?.cancel()
        animator = null
        playing = null
        playerActive = false
        outward = false
        progress = 0f
        presentationProgress = 0f
        dot.isFocusable = false
        dot.visibility = View.GONE
        overlay.strength = 0f
        overlay.invalidate()
        navigationOverride = false
        nav.setMusicPresentation(0f, false, false)
        renderer.musicFlight = null
        renderer.musicFrame = MusicGlassFrame()
        surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        surface.requestRender()
        currentPackage = null
    }

    private fun smooth(value: Float): Float { val t = value.coerceIn(0f, 1f); return t * t * t * (t * (t * 6f - 15f) + 10f) }
}
