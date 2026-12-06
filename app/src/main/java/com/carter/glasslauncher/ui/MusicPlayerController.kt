package com.carter.glasslauncher.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.session.PlaybackState
import android.opengl.GLSurfaceView
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.doOnLayout
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.gl.MusicPlayerFrame
import com.carter.glasslauncher.gl.PlayerTween
import com.carter.glasslauncher.ui.view.SegmentedNav
import com.carter.glasslauncher.ui.view.AppFocusDrawable
import com.carter.glasslauncher.ui.view.GlassInkSymbol
import com.carter.glasslauncher.util.GlassInk
import kotlin.math.abs

/** The existing music island expands after receiving the clock's liquid reservoir. */
class MusicPlayerController(
    private val root: FrameLayout,
    private val nav: SegmentedNav,
    private val clock: View,
    private val dot: View,
    private val dock: View,
    private val renderer: GlassRenderer,
    private val surface: GLSurfaceView,
    private val observer: MusicPlaybackObserver,
    private val prepareClock: () -> Unit,
    private val clockReady: () -> Boolean,
    private val onActiveChanged: (Boolean) -> Unit,
    private val focusDock: () -> Unit,
    private val backdropLuminance: (View) -> Float = { 0f }
) {
    private val context = root.context
    private val density = root.resources.displayMetrics.density
    private fun dp(value: Float) = (value * density).toInt()
    private val panel = FrameLayout(context).apply {
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Music player"
    }
    private val art = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = GradientDrawable().apply { setColor(0x332E3D59); cornerRadius = dp(20f).toFloat() }
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title = label(17f, Color.WHITE).apply { gravity = Gravity.CENTER }
    private val artist = label(13f, 0xDDE6EAF0.toInt()).apply { gravity = Gravity.CENTER }
    private val previous = PlayerButton(context, "previous")
    private val toggle = PlayerButton(context, "toggle")
    private val next = PlayerButton(context, "next")
    private val close = PlayerButton(context, "close")
    private val controls = listOf(previous, toggle, next, close)
    private var current: MusicPlaybackObserver.Playing? = null
    private var animator: ValueAnimator? = null
    private var progress = 0f
    private var geometry = MusicPlayerFrame()
    private var generation = 0
    private var toDock = false
    var isActive = false
        private set
    private var opening = false
    private var shownArtwork: android.graphics.Bitmap? = null

    init {
        // Vertical card: title, artist and controls over the wave on top, album art below.
        // Sizes depend on the pill's width and the room above the dock; see measure().
        root.addView(panel, FrameLayout.LayoutParams(0, 0))
        listOf(title, artist, previous, toggle, next, close, art).forEach { panel.addView(it) }
        previous.setOnClickListener { observer.transport("previous") }
        toggle.setOnClickListener { observer.transport("toggle") }
        next.setOnClickListener { observer.transport("next") }
        close.setOnClickListener { close() }
        controls.forEach { button ->
            button.id = View.generateViewId()
            button.setOnKeyListener { _, key, event ->
                if (event.action != KeyEvent.ACTION_DOWN) false else when (key) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> { toDock = true; close(); true }
                    KeyEvent.KEYCODE_DPAD_UP -> { close.requestFocus(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val enabled = controls.filter { it.isEnabled }
                        val index = enabled.indexOf(button)
                        val delta = if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                        enabled.getOrNull((index + delta).coerceIn(0, enabled.lastIndex))?.requestFocus()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun label(size: Float, color: Int) = TextView(context).apply {
        textSize = size; setTextColor(color); includeFontPadding = false
        setSingleLine(true); ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
        setShadowLayer(dp(1.5f).toFloat(), 0f, dp(.5f).toFloat(), 0xAA000000.toInt())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun params(w: Float, h: Float, x: Float, y: Float) =
        FrameLayout.LayoutParams(dp(w), dp(h)).apply { leftMargin = dp(x); topMargin = dp(y) }

    fun bind(state: MusicPlaybackObserver.Playing?) {
        current = state
        if (state == null) { if (isActive) close(); return }
        val focusedControl = controls.indexOfFirst { it.hasFocus() }
        // Only touch views that changed: re-setting identical text still forces a
        // window relayout, which re-showed a stale glass frame as the player opened.
        val newTitle = state.title.ifBlank { "Music" }
        if (title.text.toString() != newTitle) title.text = newTitle
        if (artist.text.toString() != state.artist) artist.text = state.artist
        if (shownArtwork !== state.artwork) {
            shownArtwork = state.artwork
            // Upload ahead of time: the first draw of a new bitmap otherwise stalls the
            // frame where the art fades in at the end of the opening.
            state.artwork?.prepareToDraw()
            art.setImageBitmap(state.artwork)
        }
        toggle.paused = !state.isPlaying
        toggle.contentDescription = if (state.isPlaying) "Pause" else "Play"
        fun available(action: Long) = state.actions and action != 0L
        previous.isEnabled = available(PlaybackState.ACTION_SKIP_TO_PREVIOUS)
        next.isEnabled = available(PlaybackState.ACTION_SKIP_TO_NEXT)
        toggle.isEnabled = available(if (state.isPlaying) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY) || available(PlaybackState.ACTION_PLAY_PAUSE)
        controls.forEach {
            it.alpha = if (it.isEnabled) 1f else .35f
            val focusable = it.isEnabled && progress >= .999f
            it.isFocusable = focusable
            it.isFocusableInTouchMode = focusable
        }
        // Session capabilities can change while a button is focused. Keep the
        // remote inside the player and move to the nearest available control.
        if (isActive && progress >= .999f && focusedControl >= 0 && !controls[focusedControl].isEnabled) {
            controls.indices.filter { controls[it].isEnabled }
                .minByOrNull { abs(it - focusedControl) }?.let { controls[it].requestFocus() }
        }
        close.contentDescription = "Close music player"
        panel.contentDescription = "Music player: ${state.title}, ${state.artist}"
    }

    fun open() {
        if (current == null || isActive || nav.width == 0) return
        isActive = true; opening = true; toDock = false
        onActiveChanged(true)
        prepareClock()
        val ticket = ++generation
        val started = android.os.SystemClock.uptimeMillis()
        val ready = object : Runnable {
            override fun run() {
                if (ticket != generation || !isActive) return
                if (!clockReady()) {
                    if (android.os.SystemClock.uptimeMillis() - started < 2500L) { root.postDelayed(this, 16L); return }
                    stop(); return
                }
                measure()
                // Cache the static artwork/labels while their parent fades and moves.
                panel.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                panel.visibility = View.VISIBLE
                animateTo(1f)
            }
        }
        root.post(ready)
    }

    private fun measure() {
        val rootPos = IntArray(2); val pos = IntArray(2)
        root.getLocationInWindow(rootPos); nav.getLocationInWindow(pos)
        val l = (pos[0] - rootPos[0]).toFloat(); val t = (pos[1] - rootPos[1]).toFloat()
        dock.getLocationInWindow(pos)
        val dockTop = (pos[1] - rootPos[1]).toFloat() - dock.translationY
        // Same width as the mini player and starting where it sits: the pill becomes the
        // card's top, which ends a clear gap above the dock.
        val width = nav.width
        val x = l
        val playerTop = t
        val height = (dockTop - dp(DOCK_GAP) - playerTop).toInt()
        // A fresh seed per opening so the liquid never moves exactly the same way twice.
        geometry = MusicPlayerFrame(0f, l, t, l + nav.width, t + nav.height,
            x, playerTop, x + width, playerTop + height, kotlin.random.Random.nextFloat(),
            waveBottom = playerTop + dp(CONTROLS_HEIGHT))
        panel.layoutParams = FrameLayout.LayoutParams(width, height).apply { leftMargin = x.toInt(); topMargin = playerTop.toInt() }
        val w = width / density
        fun place(view: View, vw: Float, vh: Float, vx: Float, vy: Float) {
            view.layoutParams = params(vw, vh, vx, vy)
        }
        place(title, w - 80f, 26f, 40f, 16f)
        place(artist, w - 80f, 20f, 40f, 42f)
        place(previous, 48f, 48f, w / 2f - 84f, 70f)
        place(toggle, 56f, 56f, w / 2f - 28f, 66f)
        place(next, 48f, 48f, w / 2f + 36f, 70f)
        place(close, 28f, 28f, w - 38f, 10f)
        val buttonRects=FloatArray(16)
        controls.forEachIndexed { i,button ->
            val lp=button.layoutParams as FrameLayout.LayoutParams
            val at=i*4
            buttonRects[at]=x.toInt()+lp.leftMargin.toFloat()
            buttonRects[at+1]=playerTop.toInt()+lp.topMargin.toFloat()
            buttonRects[at+2]=buttonRects[at]+lp.width
            buttonRects[at+3]=buttonRects[at+1]+lp.height
        }
        geometry=geometry.copy(controlRects=buttonRects)
        // The art fills what is left below the controls, as large a square as fits.
        val artSize = minOf(width - dp(2 * ART_INSET), height - dp(CONTROLS_HEIGHT + ART_INSET))
        art.layoutParams = FrameLayout.LayoutParams(artSize, artSize).apply {
            leftMargin = (width - artSize) / 2; topMargin = dp(CONTROLS_HEIGHT)
        }
        panel.doOnLayout { refreshBackdropTone() }
    }

    fun refreshBackdropTone() {
        if (!isActive || panel.width == 0) return
        controls.forEach { it.setBackdropLuminance(backdropLuminance(it)) }
        fun ink(view: TextView, darkColor: Int, lightColor: Int) {
            val dark = GlassInk.useDark(backdropLuminance(view), view.currentTextColor == darkColor)
            val color = if (dark) darkColor else lightColor
            if (view.currentTextColor == color) return
            view.setTextColor(color)
            view.setShadowLayer(dp(1.5f).toFloat(), 0f, dp(.5f).toFloat(),
                if (dark) 0x33FFFFFF else 0xAA000000.toInt())
        }
        ink(title, GlassInk.DARK_PRIMARY, Color.WHITE)
        ink(artist, GlassInk.DARK_SECONDARY, 0xDDE6EAF0.toInt())
    }

    fun close(): Boolean {
        if (!isActive) return false
        generation++; opening = false
        if (progress <= 0f) {
            // The first animator frame is still zero. Closing here must cancel that
            // animator too, or it can reopen ghost glass after the player has closed.
            animator?.cancel(); animator = null
            endTween()
            finishClose(); return true
        }
        animateTo(0f)
        return true
    }

    private fun animateTo(end: Float) {
        animator?.cancel()
        controls.forEach { it.isFocusable = false }
        if (!ValueAnimator.areAnimatorsEnabled()) {
            apply(end)
            if (end == 0f) finishClose() else finishOpen()
            return
        }
        val length = ((if (end > progress) 950L else 850L) * abs(end - progress)).toLong().coerceAtLeast(180L)
        // Publish the new geometry before the render thread can read the tween.
        apply(progress)
        val durationScale = android.provider.Settings.Global.getFloat(context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val tween = PlayerTween(progress, end, System.nanoTime(),
            (length * durationScale * 1_000_000L).toLong())
        renderer.playerTween = tween
        // One UI sample drives both native views and glass. A second, continuous GL
        // clock can get ahead under load and flash the wrong side of the pill/card join.
        surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        val ticket = generation
        animator = ValueAnimator.ofFloat(progress, end).apply {
            duration = length
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (ticket == generation && isActive) apply(it.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled || ticket != generation) return
                    apply(end)
                    endTween()
                    if (end == 0f) finishClose() else finishOpen()
                }
            })
            start()
        }
    }

    private fun endTween() {
        renderer.playerTween = null
        surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    private fun apply(t: Float) {
        progress = t
        // Content arrives as the pill merges into the card, not after it settles.
        val reveal = smooth(.60f, .82f, t)
        panel.alpha = reveal
        panel.translationY = dp(7f) * (1f - reveal)
        // The pill's labels go as it starts to drop into the canvas.
        nav.alpha = 1f - smooth(.22f, .36f, t)
        dot.alpha = 1f - smooth(0f, .18f, t)
        dot.isFocusable = t <= 0f
        dot.isClickable = t <= 0f
        clock.alpha = 1f - smooth(0f, .12f, t)
        // Publish only after every native view has received this same animation pose.
        renderer.musicPlayer = geometry.copy(progress = t)
        surface.requestRender()
    }

    private fun finishOpen() {
        opening = false
        bind(current)
        surface.requestRender()
        val target = if (toggle.isEnabled) toggle else close
        // A plain focus request: requestFocusFromTouch() flips the window into touch
        // mode, and that relayout dropped the glass surface for a frame (a pill flash).
        val focused = target.requestFocus()
        android.util.Log.i("MusicPlayer", "Expanded, control focus=$focused")
    }
    private fun finishClose() {
        panel.visibility = View.GONE
        panel.setLayerType(View.LAYER_TYPE_NONE, null)
        nav.alpha = 1f; dot.alpha = 1f; dot.isClickable = true; clock.alpha = 1f
        progress = 0f; isActive = false
        renderer.musicPlayer = geometry.copy(progress = 0f)
        onActiveChanged(false)
        if (toDock) focusDock() else nav.focusPrimary()
        surface.requestRender()
    }
    fun stop() {
        generation++; animator?.cancel(); animator = null
        endTween()
        val wasActive = isActive
        progress = 0f; isActive = false; opening = false
        panel.visibility = View.GONE; panel.setLayerType(View.LAYER_TYPE_NONE, null)
        nav.alpha = 1f; dot.alpha = 1f; dot.isClickable = true; clock.alpha = 1f
        renderer.musicPlayer = MusicPlayerFrame()
        if (wasActive) onActiveChanged(false)
        surface.requestRender()
    }
    private companion object {
        const val CONTROLS_HEIGHT = 128f
        const val ART_INSET = 14f
        /** Breathing room in dp between the card and the dock. */
        const val DOCK_GAP = 24f
    }

    private fun smooth(a: Float, b: Float, value: Float): Float {
        val t = ((value - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

/** Native vector controls with clear remote focus; icons remain sharp above the glass. */
private class PlayerButton(context: Context, private val kind: String) : View(context), GlassInkSymbol {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var focusLight: AppFocusDrawable? = null
    private var darkInk = false
    override fun setBackdropLuminance(luminance: Float) {
        val dark = GlassInk.useDark(luminance, darkInk)
        if (dark == darkInk) return
        darkInk = dark
        focusLight?.lightGlass = dark
        invalidate()
    }
    var paused = false
        set(value) { field = value; invalidate() }
    init {
        isClickable = true; isFocusable = true; isFocusableInTouchMode = true
        defaultFocusHighlightEnabled=false
        contentDescription = when (kind) { "previous" -> "Previous track"; "next" -> "Next track"; "close" -> "Close music player"; else -> "Pause" }
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        focusLight=AppFocusDrawable(minOf(w,h)*.5f,resources.displayMetrics.density*.8f,1.4f,drawOutline=false).apply {
            lightGlass=darkInk
            alpha=if(hasFocus())255 else 0
        }
        foreground=focusLight
    }
    override fun onFocusChanged(gain: Boolean, direction: Int, old: Rect?) {
        super.onFocusChanged(gain,direction,old)
        focusLight?.alpha=if(gain)255 else 0
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        // The GL layer supplies the circular lens; this layer keeps glyphs sharp.
        canvas.save(); canvas.translate(w * .5f, h * .5f)
        val s = minOf(w, h) * .28f
        paint.color = if (darkInk) GlassInk.DARK_PRIMARY else Color.WHITE
        paint.style = Paint.Style.FILL
        if (kind == "close") {
            val half = minOf(w, h) * .22f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = resources.displayMetrics.density * 1.6f
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(-half,-half,half,half,paint)
            canvas.drawLine(half,-half,-half,half,paint)
        } else if (kind == "toggle" && !paused) {
            canvas.drawRoundRect(-s*.62f,-s,-s*.22f,s,s*.20f,s*.20f,paint)
            canvas.drawRoundRect(s*.22f,-s,s*.62f,s,s*.20f,s*.20f,paint)
        } else if (kind == "toggle") {
            triangle(canvas, -s * .66f, s * .92f, s)
        } else {
            if (kind == "previous") canvas.scale(-1f,1f)
            // Rounded, touching double triangles like the reference; no end bar.
            triangle(canvas, -s * 1.10f, 0f, s * .68f)
            triangle(canvas, 0f, s * 1.10f, s * .68f)
        }
        canvas.restore()
    }

    private fun triangle(canvas: Canvas, left: Float, right: Float, halfHeight: Float) {
        val r = halfHeight * .22f
        path.rewind()
        path.moveTo(left, -halfHeight + r)
        path.quadTo(left, -halfHeight, left + r, -halfHeight + r * .35f)
        path.lineTo(right - r, -r * .6f)
        path.quadTo(right, 0f, right - r, r * .6f)
        path.lineTo(left + r, halfHeight - r * .35f)
        path.quadTo(left, halfHeight, left, halfHeight - r)
        path.close()
        canvas.drawPath(path, paint)
    }
}
