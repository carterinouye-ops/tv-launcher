package com.carter.glasslauncher.ui

import android.content.Intent
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.opengl.GLSurfaceView
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.gl.LiquidMotion
import com.carter.glasslauncher.ui.view.AppFocusDrawable
import kotlin.math.abs

/**
 * A small continue-watching card that pulls up out of the dock above the hovered app.
 *
 * The bead starts as part of the dock's own glass (one smooth union, like a Liquid Glass
 * container), rises on a neck that pinches off, then spreads into a card a little above the
 * dock. Hovering another app with something to resume slides the formed card across; an app
 * without one drains it back into the dock. Meanwhile the clock shrinks and lifts a little
 * to make room. One per-frame loop drives everything, so any change mid-motion just retargets.
 */
class ContinueCardController(
    private val root: FrameLayout,
    private val dock: View,
    private val clock: View,
    private val surface: GLSurfaceView,
    private val renderer: GlassRenderer,
    private val onLaunch: (Intent) -> Unit,
    private val onReturnToDock: () -> Unit,
    private val onNavigateUp: () -> Unit
) : Choreographer.FrameCallback {
    private val density = root.resources.displayMetrics.density
    private fun dp(n: Float) = n * density
    private val panel get() = renderer.panels[GlassRenderer.CONTINUE_PANEL]

    private val cardWidth = dp(CARD_W).toInt()
    private val cardHeight = dp(CARD_H).toInt()
    private val card = FrameLayout(root.context).apply {
        visibility = View.INVISIBLE; isFocusable = false; isClickable = true; clipChildren = false
        descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        defaultFocusHighlightEnabled = false
    }
    private val art = ImageView(root.context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
        background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(0x33101820) }
    }
    private val badge = text(10f, true, 0xCCFFFFFF.toInt()).apply { letterSpacing = .08f }
    private val title = text(15f, true, Color.WHITE)
    private val status = text(12f, false, 0xFFD5DEE9.toInt())
    private val bar = ProgressBar(root.context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x40FFFFFF)
    }
    private val highlight = AppFocusDrawable(dp(CORNER), .9f * density, 1.5f, drawOutline = false).apply { alpha = 0 }

    private val location = IntArray(2)
    private var launch: Intent? = null
    private var pendingFocus = false
    private var boundKey: String? = null
    private var anchor: View? = null
    private var target = 0f
    private var form = 0f
    private var centreX = Float.NaN
    private var lastFrame = 0L
    private var running = false
    private var trailReady = false
    /** Extra rest offset for the clock, so other movers (the streaming swipe) add to it. */
    var clockRestY = 0f; private set

    val isShown: Boolean get() = target > 0f
    val hasActionFocus: Boolean get() = card.isFocused

    init {
        val row = LinearLayout(root.context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11f).toInt(), dp(11f).toInt(), dp(14f).toInt(), dp(11f).toInt())
        }
        val artH = cardHeight - dp(22f).toInt()
        row.addView(art, LinearLayout.LayoutParams(artH * 16 / 9, artH))
        val copy = LinearLayout(root.context).apply { orientation = LinearLayout.VERTICAL }
        copy.addView(badge, LinearLayout.LayoutParams(-1, -2))
        copy.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3f).toInt() })
        copy.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1f).toInt() })
        copy.addView(bar, LinearLayout.LayoutParams(-1, dp(3f).toInt()).apply { topMargin = dp(6f).toInt() })
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12f).toInt() })
        card.addView(row, FrameLayout.LayoutParams(-1, -1))
        card.foreground = highlight
        card.setOnFocusChangeListener { _, focused ->
            highlight.alpha = if (focused) 242 else 0
            card.animate().cancel()
            card.scaleX = 1f; card.scaleY = 1f
        }
        card.setOnClickListener { launch?.let(onLaunch) }
        card.setOnKeyListener { _, key, event ->
            if (event.action != KeyEvent.ACTION_DOWN) false else when (key) {
                KeyEvent.KEYCODE_DPAD_DOWN -> { onReturnToDock(); true }
                KeyEvent.KEYCODE_DPAD_UP -> { onNavigateUp(); true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }
        // Above the glass surface and the wallpaper views, below nothing that matters.
        root.addView(card, root.indexOfChild(dock), FrameLayout.LayoutParams(cardWidth, cardHeight))
    }

    /** Pull a card up above [tile], or slide the formed one over to it. */
    fun show(spotlight: Spotlight, tile: View) {
        if (anchor !== tile) pendingFocus = false
        launch = spotlight.launch
        val key = "${spotlight.show}|${spotlight.statusText}|${spotlight.progress}|${spotlight.artwork?.generationId}"
        if (key != boundKey) {
            boundKey = key; bind(spotlight)
            // Sliding a formed card to another app: let the new show fade in as it travels.
            if (form > .5f) card.getChildAt(0).apply { alpha = 0f; animate().alpha(1f).setDuration(260L).start() }
        }
        anchor = tile
        if (target == 0f && form <= .01f) centreX = Float.NaN
        target = 1f
        start()
    }

    /** Drain the card back into the dock. [immediate] skips the motion (e.g. on pause). */
    fun hide(immediate: Boolean = false) {
        target = 0f
        pendingFocus = false
        if (card.isFocused) onReturnToDock()
        if (immediate) {
            form = 0f; publish(); stopLoop()
            art.setImageDrawable(null); boundKey = null; launch = null; anchor = null
        } else if (form > 0f) start()
    }

    fun focusAction(): Boolean {
        if (target != 1f || launch == null) return false
        pendingFocus = true
        if (form >= .98f) {
            card.isFocusable = true
            pendingFocus = !card.requestFocus()
        }
        // Up during formation belongs to this card; finish the focus handoff once
        // the reveal completes instead of falling through to the top navigation.
        return true
    }

    /** The streaming swipe moves home as one surface; the card rides with it (glass is shifted by the renderer). */
    fun setSwipeLift(lift: Float) { swipeLift = lift; card.translationY = cardRestY - lift }
    private var swipeLift = 0f
    private var cardRestY = 0f

    private fun bind(s: Spotlight) {
        badge.text = if (s.continueWatching) "CONTINUE WATCHING" else "NEW EPISODE"
        title.text = s.show
        status.text = s.statusText ?: s.minutesLeft?.let { "$it min left" }
            ?: if (s.season != null && s.episode != null) "S${s.season} · E${s.episode}" else ""
        status.visibility = if (status.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        val p = s.progress
        bar.visibility = if (p != null) View.VISIBLE else View.GONE
        if (p != null) bar.progress = (p.coerceIn(0f, 1f) * 1000).toInt()
        if (s.artwork != null) art.setImageBitmap(s.artwork) else art.setImageDrawable(s.appArtwork)
        card.contentDescription = listOf(badge.text, title.text, status.text).filter { it.isNotBlank() }.joinToString(". ")
    }

    private fun start() {
        if (running) return
        running = true; lastFrame = 0L
        renderer.homeMotion = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopLoop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
        // Settled panels go back into the cached backdrop on the next frame.
        renderer.homeMotion = false
        surface.requestRender()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt = if (lastFrame == 0L) 1f / 60f else ((frameTimeNanos - lastFrame) / 1e9f).coerceIn(0f, .05f)
        lastFrame = frameTimeNanos
        val snap = !ValueAnimator.areAnimatorsEnabled()
        val duration = if (target > form) FORM_S else DRAIN_S
        form = if (snap) target else if (target > form) (form + dt / duration).coerceAtMost(target)
            else (form - dt / duration).coerceAtLeast(target)
        // Follow the hovered tile; the trail below turns this slide into a liquid stretch.
        anchorX()?.let { x -> centreX = if (snap || centreX.isNaN()) x else centreX + (x - centreX) * (1f - kotlin.math.exp(-dt * SLIDE_RATE)) }
        val settled = publish(snap)
        if (form == target && settled) {
            stopLoop()
            if (form == 0f) { anchor = null; centreX = Float.NaN }
        } else Choreographer.getInstance().postFrameCallback(this)
    }

    private fun anchorX(): Float? {
        val tile = anchor ?: return null
        if (!tile.isAttachedToWindow) return null
        val at = location; tile.getLocationInWindow(at)
        val half = cardWidth * .5f + dp(EDGE)
        return (at[0] + tile.width * tile.scaleX * .5f).coerceIn(half, root.width - half)
    }

    /** Writes the glass and native card for the current state; true once the glass has caught up. */
    private fun publish(snap: Boolean = false): Boolean {
        // The dock's resting top: the streaming swipe's lift is applied separately.
        val at = location; dock.getLocationInWindow(at)
        val dockTop = at[1] - dock.translationY
        // The clock makes room from the start of the drop.
        val room = LiquidMotion.smooth(0f, .6f, form)
        val scale = 1f - CLOCK_SHRINK * room
        clock.scaleX = scale; clock.scaleY = scale
        val restY = -dp(CLOCK_LIFT) * room
        renderer.clockRoomScale = 1f - CLOCK_SHRINK
        renderer.clockRoomLift = -dp(CLOCK_LIFT)
        renderer.clockRoom = room
        clock.translationY += restY - clockRestY
        clockRestY = restY

        val p = panel
        val host = renderer.panels[DOCK_PANEL]
        if (form <= 0f || centreX.isNaN()) {
            p.left = 0f; p.top = 0f; p.right = 0f; p.bottom = 0f; p.flow = 0f; p.dynamic = false
            host.musicHost = false
            card.visibility = View.INVISIBLE; card.isFocusable = false
            trailReady = false
            surface.requestRender()
            return true
        }
        val restBottom = dockTop - dp(GAP)
        val beadR = dp(DROP) * .5f
        val freeY = dockTop - dp(PINCH)
        if (form < DETACH) {
            // Liquid Glass style: the bead is part of the dock's own surface (one smooth
            // union, one material) — a bulge in its top edge that rises on a neck, which
            // thins as the blend radius shrinks and pinches off once it clears the edge.
            val a = LiquidMotion.smooth(0f, 1f, form / DETACH)
            val r = beadR * (.45f + .55f * a)
            val bulgeY = dockTop + r * .9f
            host.musicX = centreX
            host.musicY = bulgeY + (freeY - bulgeY) * a
            host.musicHalfWidth = r; host.musicHalfHeight = r
            host.musicJoin = dp(SPACING) * (1f - LiquidMotion.smooth(.45f, 1f, form / DETACH))
            host.musicExtra.fill(0f)
            host.musicHost = true
            p.left = 0f; p.top = 0f; p.right = 0f; p.bottom = 0f; p.flow = 0f; p.dynamic = true
            trailReady = false
            card.visibility = View.INVISIBLE; card.isFocusable = false
            surface.requestRender()
            return false
        }
        host.musicHost = false
        // Free of the dock, the bead spreads into the card just above it.
        val spread = LiquidMotion.smooth(0f, 1f, (form - DETACH) / (1f - DETACH))
        val centreY = freeY + (restBottom - cardHeight * .5f - freeY) * spread
        val halfW = beadR + (cardWidth * .5f - beadR) * spread
        val halfH = beadR + (cardHeight * .5f - beadR) * spread
        p.left = centreX - halfW; p.right = centreX + halfW
        p.top = centreY - halfH; p.bottom = centreY + halfH
        p.cornerRadius = (beadR + (dp(CORNER) - beadR) * spread).coerceAtMost(halfH)
        p.flatness = 0f
        // Lagging copy for the smooth union: the bead stretching as it spreads, and the
        // card's trailing edge while it slides between apps.
        if (!trailReady) {
            p.trailLeft = p.left; p.trailRight = p.right
            p.trailTop = p.top; p.trailBottom = p.bottom
            trailReady = true
        }
        val k = if (snap) 1f else TRAIL_DAMPING
        p.trailLeft += (p.left - p.trailLeft) * k; p.trailRight += (p.right - p.trailRight) * k
        p.trailTop += (p.top - p.trailTop) * k; p.trailBottom += (p.bottom - p.trailBottom) * k
        val lag = abs(p.left - p.trailLeft) + abs(p.right - p.trailRight) +
            abs(p.top - p.trailTop) + abs(p.bottom - p.trailBottom)
        val settled = lag < dp(.5f)
        p.flow = if (settled) 0f else dp(FLOW)
        p.dynamic = !settled || form != target

        // Native content appears once the glass has nearly formed.
        card.visibility = View.VISIBLE
        val reveal = LiquidMotion.smooth(.85f, 1f, form)
        card.alpha = reveal
        val enter = .94f + .06f * reveal
        if (!card.isFocused) { card.scaleX = enter; card.scaleY = enter }
        card.translationX = centreX - cardWidth * .5f
        cardRestY = restBottom - cardHeight
        card.translationY = cardRestY - swipeLift
        card.isFocusable = form >= .98f && target == 1f && launch != null
        if (pendingFocus && card.isFocusable) {
            pendingFocus = false
            card.requestFocus()
        }
        surface.requestRender()
        return settled
    }

    private fun text(size: Float, bold: Boolean, color: Int) = TextView(root.context).apply {
        textSize = size; setTextColor(color); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        LauncherInk.text(this)
    }

    fun dispose() { stopLoop(); root.removeView(card) }

    private companion object {
        const val CARD_W = 330f
        const val CARD_H = 86f
        const val CORNER = 22f
        const val GAP = 14f
        const val DROP = 34f
        /** Bead centre height above the dock's top edge when it pinches off. */
        const val PINCH = 30f
        /** Blend radius between the dock and the bead, like a glass container's spacing. */
        const val SPACING = 40f
        /** Share of the forming motion spent joined to the dock. */
        const val DETACH = .42f
        const val DOCK_PANEL = 2
        const val EDGE = 36f
        const val FLOW = 26f
        const val CLOCK_SHRINK = .14f
        const val CLOCK_LIFT = 26f
        const val FORM_S = .62f
        const val DRAIN_S = .48f
        const val SLIDE_RATE = 11f
        const val TRAIL_DAMPING = .22f
    }
}
