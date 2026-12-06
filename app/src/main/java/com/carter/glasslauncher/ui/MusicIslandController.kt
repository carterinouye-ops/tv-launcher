package com.carter.glasslauncher.ui

import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.graphics.RectF
import android.opengl.GLSurfaceView
import android.view.KeyEvent
import android.view.View
import android.widget.RelativeLayout
import android.view.animation.LinearInterpolator
import androidx.core.view.doOnLayout
import com.carter.glasslauncher.gl.MusicPath
import com.carter.glasslauncher.gl.MusicNavigationMotion
import com.carter.glasslauncher.gl.MusicFlight
import com.carter.glasslauncher.gl.MusicGlassFrame
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.view.MusicDotView
import com.carter.glasslauncher.ui.view.MusicDropletOverlay
import com.carter.glasslauncher.ui.view.SegmentedNav

/** Home leaves the music pill; pause returns Home, then peels the song light into its own bead. */
class MusicIslandController(
    private val root: View,
    private val nav: SegmentedNav,
    private val dot: MusicDotView,
    private val overlay: MusicDropletOverlay,
    private val renderer: GlassRenderer,
    private val surface: GLSurfaceView,
    private val onNavigationFocused: (Int) -> Unit,
    private val onNavigationChosen: (Int) -> Unit,
    private val onNavigationDown: (Int) -> Unit,
    private val resumeMusic: () -> Boolean,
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
    private var lastLitWave = com.carter.glasslauncher.gl.MusicWaveFrame()
    private var pausedWave = com.carter.glasslauncher.gl.MusicWaveFrame()
    private var pausedTransfer = 0f
    private var relaxation: ValueAnimator? = null
    private val pausedMusic = PausedMusicController(root, nav, renderer, surface, resumeMusic) { transfer, colors ->
        pausedTransfer = transfer
        pausedWave = pausedWave.copy(color=colors.color, secondary=colors.secondary, tertiary=colors.tertiary)
        publishPausedLight()
    }

    fun refreshBackdropTone(sample: (View) -> Float) {
        dots.forEach { button -> button.doOnLayout { button.setBackdropLuminance(sample(button)) } }
        pausedMusic.button.doOnLayout { pausedMusic.button.setBackdropLuminance(sample(pausedMusic.button)) }
    }
    private var navigationOverride = false
    private var playerActive = false
    private var path: MusicPath? = null
    private var dotShift = 0f
    /** The selector's departure, held until a returning paused ball has fused back in. */
    private var pendingFlight: (() -> Unit)? = null
    private val dots = listOf(dot, MusicDotView(root.context).apply { navigationIndex = 1 },
        MusicDotView(root.context).apply { navigationIndex = 2 })
    private var navigationAnimator: ValueAnimator? = null
    private var navigationExpansion = 0f
    private val navigationMotion = MusicNavigationMotion()
    private var navigationExpanded = false
    val hasMusicNavigation: Boolean get() = outward && presentationProgress >= .999f && !playerActive
    fun focusedNavigationSegment() = dots.indexOfFirst { it.hasFocus() }
    fun focusNavigation(index: Int) {
        if (!hasMusicNavigation) { nav.focusSegment(index); return }
        expandNavigation(true)
        dots[index.coerceIn(0, 2)].requestFocus()
    }
    private val density get() = root.resources.displayMetrics.density

    init {
        // Keep the nav outside the backdrop cache throughout its lifetime. Its PNG is
        // tiny; this avoids full-screen cache rebuilds at liquid attach/detach boundaries.
        renderer.panels[0].dynamic = true
        renderer.panels[3].dynamic = true
        val parent = dot.parent as RelativeLayout
        dots.drop(1).forEach { extra ->
            parent.addView(extra, RelativeLayout.LayoutParams((32f * density).toInt(), (32f * density).toInt()).apply {
                addRule(RelativeLayout.ALIGN_PARENT_END)
            })
            extra.visibility = View.GONE
        }
        dots.forEachIndexed { index, button ->
            button.onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
                if (focused) {
                    expandNavigation(true)
                    onNavigationFocused(index)
                }
            }
            button.setOnClickListener { onNavigationChosen(index) }
            button.setOnKeyListener { _, key, event ->
                if (event.action != KeyEvent.ACTION_DOWN) false else when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (index == 0) nav.focusPrimary() else focusNavigation(index - 1)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { focusNavigation((index + 1).coerceAtMost(2)); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { onNavigationDown(index); true }
                    else -> false
                }
            }
        }
        nav.onWaveFrame = { frame ->
            if (frame.amount > 0f) lastLitWave = frame
            // Hold the live light back while the returning ball is still carrying it in.
            if (playing?.isPlaying == true && pendingFlight == null) renderer.musicWave = frame
            if (renderer.browseFrame == null) surface.requestRender()
        }
        nav.onMusicChosen = { currentPackage?.let(openPlayer) }
        nav.onMusicFocused = { expandNavigation(false) }
        nav.onSegmentRight = { if (dot.isFocusable && dot.visibility == View.VISIBLE) dot.requestFocus() else false }
    }

    fun onMusicChanged(state: MusicPlaybackObserver.Playing?) {
        val wasPaused = playing?.isPlaying == false
        playing = state
        if (state?.isPlaying == false && !wasPaused) relaxPausedLight()
        else if (state?.isPlaying != false) { relaxation?.cancel(); relaxation=null }
        if (state != null) {
            currentPackage = state.packageName
            nav.setNowPlaying(state.title, state.artist, state.artwork)
        }
        pausedMusic.onState(state, lastLitWave, outward || progress > 0f)
        if (state == null) renderer.musicWave = com.carter.glasslauncher.gl.MusicWaveFrame()
        if (playerActive) { present(); return }
        val active = state?.isPlaying == true
        if (nav.width == 0 || root.width == 0) {
            root.doOnLayout { onMusicChanged(playing) }
            return
        }
        if (active == outward) { if (!active && progress <= 0f) pausedMusic.pillReturned(); return }
        val hadNavigationFocus = dots.any { it.hasFocus() }
        pendingFlight = null; pausedMusic.onReattached = null
        if (!active) { expandNavigation(false, immediate = true); nav.setSelected(0) }
        outward = active
        if (active) navigationOverride = false
        animator?.cancel()
        measure()
        // Pause: once the selector is back home the remaining light stays ahead of it.
        if (!active) renderer.heldReveal = origin.centerX() - origin.width() * .5f * .3f
        if (!active && hadNavigationFocus) {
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
            if (active) renderer.heldReveal = GlassRenderer.NO_REVEAL_LIMIT
            render()
            return
        }
        val launch = {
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
                        // Out: the travelling limit is gone, so stop holding the light back.
                        if (end >= 1f) renderer.heldReveal = GlassRenderer.NO_REVEAL_LIMIT
                        render()
                        renderer.musicFlight = null
                        surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                        surface.requestRender()
                    }
                })
                start()
            }
        }
        if (active && pausedMusic.isOut) {
            // Play: the ball first carries its light back into the pill; once it has fused,
            // the selector leaves and the live light follows it out.
            pendingFlight = launch
            pausedMusic.onReattached = { pendingFlight?.let { pendingFlight = null; it() } }
        } else launch()
    }

    private fun publishPausedLight() {
        if (playing?.isPlaying != false) return
        renderer.musicWave = pausedWave.copy(amount=pausedWave.amount *
            (1f-com.carter.glasslauncher.gl.PausedMusicMotion.smooth(pausedTransfer/.64f)))
        surface.requestRender()
    }

    private fun relaxPausedLight() {
        relaxation?.cancel()
        pausedTransfer=0f
        val from=lastLitWave.copy(amount=1f)
        pausedWave=from
        if (!ValueAnimator.areAnimatorsEnabled()) {
            pausedWave=from.copy(energy=0f,bass=0f,highs=0f,vocalPulse=0f,bassPulse=0f,highPulse=0f,motion=0f)
            publishPausedLight();return
        }
        relaxation=ValueAnimator.ofFloat(0f,1f).apply {
            duration=1400L
            interpolator=LinearInterpolator()
            addUpdateListener {
                val value=it.animatedValue as Float
                val remaining=1f-com.carter.glasslauncher.gl.PausedMusicMotion.smooth(value)
                pausedWave=pausedWave.copy(energy=from.energy*remaining,bass=from.bass*remaining,highs=from.highs*remaining,
                    vocalPulse=from.vocalPulse*remaining,bassPulse=from.bassPulse*remaining,highPulse=from.highPulse*remaining,
                    motion=from.motion*remaining,time=from.time+value*1.4f*(.5f+.5f*remaining))
                publishPausedLight()
            };start()
        }
    }

    private fun measure() {
        root.getLocationInWindow(rootLocation)
        nav.getLocationInWindow(location)
        host.set((location[0] - rootLocation[0]).toFloat(), (location[1] - rootLocation[1]).toFloat(),
            (location[0] - rootLocation[0] + nav.width).toFloat(), (location[1] - rootLocation[1] + nav.height).toFloat())
        // Keep the shared path in Home resting coordinates while the browser lifts its views.
        host.offset(-(nav.parent as View).translationX, -(nav.parent as View).translationY)
        nav.selectionBounds(origin)
        origin.offset(host.left, host.top)
        // The dot is GONE initially, so derive its keyline from the nav's parent.
        val parent = dot.parent as View
        parent.getLocationInWindow(location)
        val size = 32f * density
        // Home rests the same gap from the pill as the paused-music ball on the left.
        val left = host.right + com.carter.glasslauncher.gl.PausedMusicMotion.GAP_DP * density
        target.set(left, host.centerY() - size * .5f, left + size, host.centerY() + size * .5f)
        // The dots are laid out at the parent's end; shift them onto the target.
        dotShift = left - (location[0] - rootLocation[0] + parent.width - size) + (nav.parent as View).translationX
        path = MusicPath(origin.centerX(), origin.width() * .5f, origin.height() * .5f,
            host.right, host.centerY(), target.centerX(), size * .5f)
    }

    private fun render() {
        val frame = path?.frame(progress, returning = !outward) ?: return
        val p = frame.phase
        presentationProgress = p
        renderer.musicFrame = frame
        val previousStrength = overlay.strength
        // The selector's highlight dissolves as it melts into the pill's wall.
        overlay.strength = path!!.selectorAt(p)
        if (overlay.strength > 0f || previousStrength > 0f) {
            overlay.drop.set(frame.x - frame.rx, frame.y - frame.ry, frame.x + frame.rx, frame.y + frame.ry)
            overlay.invalidate()
        }
        present()
        // ValueAnimator emits its zero frame synchronously; later frames must restore visibility.
        dot.visibility = if (p > 0f) View.VISIBLE else View.GONE
        // Reveal Home only once the travelling glass covers its final icon position.
        dot.alpha = smooth((p - .94f) / .06f)
        // Pause: the ball starts gathering just before the selector is home, so the light
        // it pushed ahead flows straight into the ball.
        if (!outward && p <= PAUSE_HANDOFF) pausedMusic.pillReturned()
        dot.isFocusable = p >= .999f && outward
        renderNavigation()
        if (p <= 0f) {
            dot.visibility = View.GONE
            overlay.strength = 0f
            overlay.invalidate()
            if (!outward) { currentPackage = null; navigationOverride = false; pausedMusic.pillReturned() }
        }
        surface.requestRender()
    }

    private fun present() = nav.setMusicPresentation(presentationProgress, navigationOverride, playing?.isPlaying == true)

    fun setPlayerActive(active: Boolean) {
        playerActive = active
        if (active) { expandNavigation(false, immediate = true); pausedMusic.suspend(true) }
        if (!active) { onMusicChanged(playing); pausedMusic.suspend(false) }
    }

    fun closeNavigation(): Boolean {
        if (pausedMusic.close()) return true
        if (navigationExpanded && outward) {
            nav.focusPrimary()
            expandNavigation(false)
            return true
        }
        if (!navigationOverride || !outward) return false
        navigationOverride = false
        present()
        return true
    }

    fun onDockFocus() {
        expandNavigation(false)
        if (navigationOverride && outward) { navigationOverride = false; present() }
    }

    fun stop() {
        relaxation?.cancel();relaxation=null
        pendingFlight = null; pausedMusic.onReattached = null
        renderer.heldReveal = GlassRenderer.NO_REVEAL_LIMIT
        pausedMusic.stop()
        lastLitWave = com.carter.glasslauncher.gl.MusicWaveFrame()
        renderer.musicWave = com.carter.glasslauncher.gl.MusicWaveFrame()
        expandNavigation(false, immediate = true)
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

    private fun expandNavigation(expanded: Boolean, immediate: Boolean = false) {
        val target = if (expanded && hasMusicNavigation) 1f else 0f
        if (!immediate && navigationExpanded == (target == 1f)) return
        navigationExpanded = target == 1f
        navigationAnimator?.cancel()
        if (immediate || !ValueAnimator.areAnimatorsEnabled()) {
            navigationExpansion = target
            renderNavigation()
            surface.requestRender()
            return
        }
        // The glass necks thin as the two new beads grow and separate. Reverse the
        // same path when focus returns to music or the dock.
        navigationAnimator = ValueAnimator.ofFloat(navigationExpansion, target).apply {
            duration = (MusicNavigationMotion.DURATION_MS * kotlin.math.abs(target - navigationExpansion)).toLong().coerceAtLeast(1)
            interpolator = LinearInterpolator()
            addUpdateListener {
                navigationExpansion = it.animatedValue as Float
                renderNavigation()
                surface.requestRender()
            }
            start()
        }
    }

    private fun renderNavigation() {
        renderer.musicNavigationExpansion = navigationExpansion
        navigationMotion.update(navigationExpansion)
        dots.forEachIndexed { i, button ->
            button.translationX = dotShift + navigationMotion.x[i] * density
            button.focusHighlightAmount = navigationMotion.focusOutline
            if (i > 0) {
                button.visibility = if ((navigationExpansion > 0f || navigationExpanded) && outward && !playerActive) View.VISIBLE else View.GONE
                button.alpha = navigationMotion.icon[i]
                button.isFocusable = navigationExpanded && hasMusicNavigation
                button.isClickable = button.isFocusable
            }
        }
    }

    private fun smooth(value: Float): Float { val t = value.coerceIn(0f, 1f); return t * t * t * (t * (t * 6f - 15f) + 10f) }
    private companion object {
        const val PAUSE_HANDOFF = .08f
    }
}
