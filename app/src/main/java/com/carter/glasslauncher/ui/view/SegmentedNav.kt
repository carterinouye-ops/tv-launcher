package com.carter.glasslauncher.ui.view

import android.content.Context
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.carter.glasslauncher.R
import com.carter.glasslauncher.util.applyGlassShadowOnly
import com.carter.glasslauncher.util.dp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The sliding segmented control: a clear glass pill holding several labels,
 * with a lighter "thumb" pill that slides under whichever segment is current.
 *
 * The thumb tracks *focus* while the user is inside the control, and settles back on the
 * selected segment when focus leaves — so arrowing across it reads as one continuous
 * sliding highlight rather than three separate buttons lighting up.
 */
class SegmentedNav @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val musicWaves = MusicWaveView(context)
    private val thumb = LiquidSelectionView(context)
    private val row = LinearLayout(context)
    private val labels = mutableListOf<TextView>()
    private val musicRow = LinearLayout(context)
    private val musicTitle = TextView(context)
    private val musicArtist = TextView(context)
    private var musicPresented = false

    /** Index whose segment the thumb rests on when focus is elsewhere. */
    var selectedIndex: Int = 0
        private set

    /** Invoked when a segment is clicked/confirmed. */
    var onSegmentChosen: ((Int) -> Unit)? = null
    var onSegmentFocused: ((Int) -> Unit)? = null
    var onSegmentDown: ((Int) -> Boolean)? = null
    var onSegmentRight: (() -> Boolean)? = null
    var onWaveFrame: ((Float, Float, Int, Int, Float, Float, Float, Float) -> Unit)?
        get() = musicWaves.onWaveFrame
        set(value) { musicWaves.onWaveFrame = value }
    var onMusicChosen: (() -> Unit)? = null
    var onMusicDown: (() -> Boolean)? = null


    init {
        clipChildren = false
        clipToPadding = false
        val inset = dp(THUMB_INSET_DP).toInt()
        setPadding(inset, inset, inset, inset)
        // Same path as the dock and the card. Building the drawable directly here is how
        // this panel ended up with no elevation and a different edge treatment from the
        // other two.
        applyGlassShadowOnly(cornerRadiusDp = PILL_RADIUS_DP, elevationDp = GLASS_ELEVATION_DP)

        // One persistent shape changes its leading/trailing edges independently.
        // Labels stay above the liquid surface and never stretch with it.
        musicWaves.alpha = 0f
        addView(musicWaves, LayoutParams(0, LayoutParams.MATCH_PARENT))
        addView(thumb, LayoutParams(0, LayoutParams.MATCH_PARENT))

        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        musicRow.orientation = LinearLayout.HORIZONTAL
        musicRow.gravity = Gravity.CENTER_VERTICAL
        musicRow.setPadding(dp(11f).toInt(), 0, dp(11f).toInt(), 0)
        musicRow.alpha = 0f
        musicRow.isClickable = false
        musicRow.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val text = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setLayerType(View.LAYER_TYPE_HARDWARE, null) }
        listOf(musicTitle, musicArtist).forEach {
            it.includeFontPadding = false
            it.gravity = Gravity.CENTER
            it.setSingleLine(true)
            it.ellipsize = TextUtils.TruncateAt.END
            it.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            // A soft dark halo keeps the title legible over the bright wave behind it.
            it.setShadowLayer(dp(4f), 0f, 0f, 0xCC000000.toInt())
            text.addView(it, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        musicTitle.textSize = 10.5f
        musicArtist.textSize = 9f
        musicArtist.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        musicRow.addView(text, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        musicRow.setOnClickListener { onMusicChosen?.invoke() }
        musicRow.setOnKeyListener { _, key, event ->
            if (event.action != android.view.KeyEvent.ACTION_DOWN) false else when (key) {
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> onSegmentRight?.invoke() == true
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> onMusicDown?.invoke() == true
                else -> false
            }
        }
        // Zero measured width keeps long track names from expanding the wrap-content pill.
        addView(musicRow, LayoutParams(0, LayoutParams.MATCH_PARENT))
    }

    fun setSegments(titles: List<String>) {
        row.removeAllViews()
        labels.clear()
        titles.forEachIndexed { index, title ->
            val tv = TextView(context).apply {
                text = title
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                includeFontPadding = false
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                setTextAppearance(R.style.Text_NavSegment)
                setShadowLayer(dp(1f), 0f, dp(0.5f), 0x66000000)
                val h = dp(SEGMENT_H_PADDING_DP).toInt()
                setPadding(h, 0, h, 0)
                setOnClickListener { choose(index) }
                setOnKeyListener { _, key, event ->
                    if (event.action != android.view.KeyEvent.ACTION_DOWN) false
                    else when (key) {
                        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> {
                            labels.getOrNull((index - 1).coerceAtLeast(0))?.requestFocus()
                            true
                        }
                        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (index == labels.lastIndex && onSegmentRight?.invoke() == true) return@setOnKeyListener true
                            labels.getOrNull((index + 1).coerceAtMost(labels.lastIndex))?.requestFocus()
                            true
                        }
                        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> onSegmentDown?.invoke(index) == true
                        else -> false
                    }
                }
                onFocusChangeListener = OnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) {
                        moveThumbTo(index, animate = true)
                        onSegmentFocused?.invoke(index)
                    }
                    else post {
                        if (!hasFocusInside()) {
                            moveThumbTo(selectedIndex, animate = true)
                            onSegmentFocused?.invoke(-1)
                        }
                    }
                    refreshLabelColors()
                }
            }
            labels += tv
            row.addView(
                tv,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        post {
            moveThumbTo(selectedIndex, animate = false)
            refreshLabelColors()
        }
    }

    /** Marks a segment as the resting one (e.g. Home after returning from an Intent). */
    fun setSelected(index: Int) {
        selectedIndex = index.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        if (!hasFocusInside()) moveThumbTo(selectedIndex, animate = true)
        refreshLabelColors()
    }

    fun focusedSegment() = labels.indexOfFirst { it.hasFocus() }

    fun focusSegment(index: Int) = labels.getOrNull(index)?.requestFocus()

    fun focusSelected() = labels.getOrNull(selectedIndex)?.requestFocus()
    fun focusPrimary() = if (musicPresented) musicRow.requestFocus() else focusSelected()

    fun setNowPlaying(title: String, artist: String, artwork: android.graphics.Bitmap?) {
        musicWaves.setArtwork(artwork)
        // Unchanged text is skipped: re-setting it relays out the whole window mid-animation.
        val shownTitle = title.ifBlank { "Music playing" }
        if (musicTitle.text.toString() != shownTitle) musicTitle.text = shownTitle
        if (musicArtist.text.toString() != artist) musicArtist.text = artist
        musicArtist.visibility = if (artist.isBlank()) GONE else VISIBLE
        musicRow.contentDescription = listOf("Now playing", title, artist).filter { it.isNotBlank() }.joinToString(": ")
    }

    fun setMusicPresentation(progress: Float, navigationOverride: Boolean, playing: Boolean) {
        val p = progress.coerceIn(0f, 1f)
        // While the selector leaves, fade and slide the label rows as cached GPU layers
        // rather than re-rendering their shadowed text on every frame.
        val layer = if (p > 0f && p < 1f && !navigationOverride) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
        if (row.layerType != layer) row.setLayerType(layer, null)
        if (musicRow.layerType != layer) musicRow.setLayerType(layer, null)
        // The labels clear and the music fills in while the selector is still gliding
        // out, rather than after it has gone; the glass reveals the light behind it.
        val leaving = smooth((p - .04f) / .30f)
        val arriving = smooth((p - .10f) / .34f)
        row.alpha = if (navigationOverride) 1f else 1f - leaving
        row.translationX = if (navigationOverride) 0f else dp(20f) * leaving
        row.scaleX = if (navigationOverride) 1f else 1f - .10f * leaving
        musicRow.alpha = if (navigationOverride) 0f else arriving
        musicRow.translationX = -dp(8f) * (1f - arriving)
        val music = !navigationOverride && p > .40f
        if (music != musicPresented) {
            val musicHadFocus = musicRow.hasFocus()
            musicRow.isFocusable = music
            musicRow.isClickable = music
            musicRow.importantForAccessibility = if (music) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            row.importantForAccessibility = if (music) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
            if (music && hasFocusInside()) musicRow.requestFocus()
            labels.forEach { it.isFocusable = !music; it.isClickable = !music }
            if (!music && musicHadFocus) focusSelected()
            musicPresented = music
        }
        musicWaves.alpha = if (navigationOverride) 0f else arriving
        musicWaves.playing = playing && !navigationOverride && p > 0f
        thumb.alpha = if (navigationOverride || p <= 0f) 1f else 0f
    }

    private fun smooth(value: Float): Float { val t = value.coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    /** Snapshot the live inner lens so the music bead leaves from the actual selection. */
    fun selectionBounds(out: RectF) {
        thumb.copyBounds(out)
        out.offset(thumb.left.toFloat(), thumb.top.toFloat())
    }

    fun setMusicDeparture(progress: Float) {
        // The lens is carried by the departing drop, then reforms under the labels.
        thumb.alpha = if (progress <= 0f) 1f else ((progress - .68f) / .22f).coerceIn(0f, 1f)
    }

    private fun choose(index: Int) {
        selectedIndex = index
        refreshLabelColors()
        onSegmentChosen?.invoke(index)
    }

    private fun hasFocusInside() = labels.any { it.hasFocus() }

    private fun moveThumbTo(index: Int, animate: Boolean) {
        val target = labels.getOrNull(index) ?: return
        if (target.width == 0) {
            post { moveThumbTo(index, animate = false) }
            return
        }
        thumb.moveTo(target.x, target.x + target.width, animate)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // The overlay must not determine this wrap-content control's measured width.
        musicWaves.layout(0, 0, width, height)
        thumb.layout(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        // Its manual overlay width must also reach the child text's weighted measurement.
        musicRow.measure(MeasureSpec.makeMeasureSpec(width - paddingLeft - paddingRight, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height - paddingTop - paddingBottom, MeasureSpec.EXACTLY))
        musicRow.layout(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { moveThumbTo(focusedSegment().takeIf { it >= 0 } ?: selectedIndex, animate = false) }
    }

    /** The segment under the thumb reads at full strength; the others sit back. */
    private fun refreshLabelColors() {
        val lit = labels.indexOfFirst { it.hasFocus() }.takeIf { it >= 0 } ?: selectedIndex
        labels.forEachIndexed { i, tv ->
            tv.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (i == lit) R.color.text_primary else R.color.text_secondary
                )
            )
        }
    }

    companion object {
        private const val PILL_RADIUS_DP = 17.6f

        /** Matches the other glass panels. */
        private const val GLASS_ELEVATION_DP = 8f
        private const val THUMB_INSET_DP = 4f
        private const val SEGMENT_H_PADDING_DP = 17.6f
    }
}

/** Spring-driven edges make a single glass lens stretch, squeeze, and settle in place. */
private class LiquidSelectionView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.65f)
        color = 0x40FFFFFF
    }
    private val rect = RectF()
    private var leftEdge = 0f
    private var rightEdge = 0f
    private var leftVelocity = 0f
    private var rightVelocity = 0f
    private var targetLeft = 0f
    private var targetRight = 0f
    private var direction = 1
    private var initialized = false
    private var running = false
    private var previousFrame = 0L

    private val frame = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            var remaining = if (previousFrame == 0L) 1f / 60f
                else ((now - previousFrame) / 1_000_000_000f).coerceIn(0f, 1f / 30f)
            previousFrame = now
            // Small steps keep the spring stable at either 30 or 60 Hz.
            while (remaining > 0f) {
                val dt = min(remaining, 1f / 120f)
                val leftLeads = direction < 0
                val lk = if (leftLeads) 560f else 310f
                val rk = if (leftLeads) 310f else 560f
                val ld = if (leftLeads) 38f else 31f
                val rd = if (leftLeads) 31f else 38f
                leftVelocity += ((targetLeft - leftEdge) * lk - leftVelocity * ld) * dt
                rightVelocity += ((targetRight - rightEdge) * rk - rightVelocity * rd) * dt
                leftEdge += leftVelocity * dt
                rightEdge += rightVelocity * dt
                remaining -= dt
            }
            val settled = abs(targetLeft - leftEdge) < dp(0.08f) &&
                abs(targetRight - rightEdge) < dp(0.08f) &&
                abs(leftVelocity) < dp(0.6f) && abs(rightVelocity) < dp(0.6f)
            if (settled) {
                leftEdge = targetLeft
                rightEdge = targetRight
                leftVelocity = 0f
                rightVelocity = 0f
                running = false
                previousFrame = 0L
            } else postOnAnimation(this)
            invalidate()
        }
    }

    fun moveTo(left: Float, right: Float, animate: Boolean) {
        if (initialized && left == targetLeft && right == targetRight && animate) return
        targetLeft = left
        targetRight = right
        if (!initialized || !animate || !ValueAnimator.areAnimatorsEnabled()) {
            removeCallbacks(frame)
            running = false
            previousFrame = 0L
            leftEdge = left
            rightEdge = right
            leftVelocity = 0f
            rightVelocity = 0f
            initialized = true
            invalidate()
            return
        }
        direction = if (left + right < leftEdge + rightEdge) -1 else 1
        if (!running) {
            running = true
            previousFrame = 0L
            postOnAnimation(frame)
        }
    }

    fun copyBounds(out: RectF) { out.set(leftEdge, 0f, rightEdge, height.toFloat()) }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fill.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
            intArrayOf(0x32FFFFFF, 0x10FFFFFF), null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!initialized || width <= 0 || height <= 0) return
        val targetWidth = max(targetRight - targetLeft, 1f)
        val stretch = ((rightEdge - leftEdge - targetWidth) / targetWidth).coerceIn(-0.2f, 0.5f)
        val speed = ((abs(leftVelocity) + abs(rightVelocity)) / dp(1800f)).coerceIn(0f, 1f)
        val squeeze = (max(stretch, 0f) * 0.18f + speed * 0.035f).coerceAtMost(0.10f)
        val insetY = height * squeeze / 2f + rim.strokeWidth / 2f
        // Clamp geometry, rather than clipping the canvas, so end segments stay rounded.
        val l = leftEdge.coerceIn(0f, width.toFloat()) + rim.strokeWidth / 2f
        val r = rightEdge.coerceIn(l + 1f, max(l + 1f, width - rim.strokeWidth / 2f))
        rect.set(l, insetY, r, height - insetY)
        val radius = rect.height() / 2f
        canvas.drawRoundRect(rect, radius, radius, fill)
        rim.alpha = (64 + speed * 30f).toInt()
        canvas.drawRoundRect(rect, radius, radius, rim)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        running = false
        previousFrame = 0L
        leftEdge = targetLeft
        rightEdge = targetRight
        leftVelocity = 0f
        rightVelocity = 0f
        super.onDetachedFromWindow()
    }
}
