package com.carter.glasslauncher.ui.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.carter.glasslauncher.util.dp
import com.carter.glasslauncher.util.GlassInk
import kotlin.math.sin
import kotlin.math.cos

/** Home/navigation button carried out of the music island. The GL layer draws its glass. */
class MusicDotView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs), GlassInkSymbol {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2FFFFFF.toInt(); style = Paint.Style.STROKE
        strokeWidth = dp(1.6f); strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val house = Path()
    private var darkInk = false
    override fun setBackdropLuminance(luminance: Float) {
        val dark = GlassInk.useDark(luminance, darkInk)
        if (dark == darkInk) return
        darkInk = dark
        focusHighlight.lightGlass = dark
        paint.color = if (dark) GlassInk.DARK_PRIMARY else 0xF2FFFFFF.toInt()
        invalidate()
    }
    private val focusHighlight = AppFocusDrawable(dp(16f), dp(.9f), emphasis = 1.5f, drawOutline = false)
    private var focusStrength = 0f
    private var focusAnimator: ValueAnimator? = null
    var focusHighlightAmount = 1f
        set(value) { if (field != value) { field = value; invalidate() } }
    var navigationIndex = 0
        set(value) {
            field = value
            contentDescription = listOf("Home", "Inputs", "Settings")[value]
            invalidate()
        }

    init { isClickable = true; isFocusable = false; contentDescription = "Home" }

    override fun onDraw(canvas: Canvas) {
        val x = width * .5f; val y = height * .5f
        if (focusStrength > 0f && focusHighlightAmount > 0f) {
            focusHighlight.alpha = (255f * .95f * focusStrength * focusHighlightAmount).toInt()
            focusHighlight.draw(canvas)
        }
        house.rewind()
        if (navigationIndex == 1) {
            canvas.drawRoundRect(x - dp(7f), y - dp(5f), x + dp(7f), y + dp(4f), dp(1.5f), dp(1.5f), paint)
            canvas.drawLine(x, y + dp(4f), x, y + dp(7f), paint)
            canvas.drawLine(x - dp(3f), y + dp(7f), x + dp(3f), y + dp(7f), paint)
            for (i in -2..2) canvas.drawLine(x + dp(i * 2f), y - dp(2f), x + dp(i * 2f), y + dp(1f), paint)
        } else if (navigationIndex == 2) {
            repeat(32) { i ->
                val angle = i * Math.PI / 16.0 - Math.PI / 2.0
                val radius = dp(if (i % 4 in 1..2) 7f else 5.5f)
                val px = x + cos(angle).toFloat() * radius
                val py = y + sin(angle).toFloat() * radius
                if (i == 0) house.moveTo(px, py) else house.lineTo(px, py)
            }
            house.close()
            canvas.drawPath(house, paint)
            canvas.drawCircle(x, y, dp(2.4f), paint)
        } else {
            house.moveTo(x - dp(7f), y - dp(.5f))
            house.lineTo(x, y - dp(6f))
            house.lineTo(x + dp(7f), y - dp(.5f))
            house.moveTo(x - dp(5.2f), y - dp(1.7f))
            house.lineTo(x - dp(5.2f), y + dp(6f))
            house.lineTo(x - dp(1.8f), y + dp(6f))
            house.lineTo(x - dp(1.8f), y + dp(1.5f))
            house.lineTo(x + dp(1.8f), y + dp(1.5f))
            house.lineTo(x + dp(1.8f), y + dp(6f))
            house.lineTo(x + dp(5.2f), y + dp(6f))
            house.lineTo(x + dp(5.2f), y - dp(1.7f))
            canvas.drawPath(house, paint)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        focusHighlight.setBounds(0, 0, w, h)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        focusAnimator?.cancel()
        val target = if (gainFocus) 1f else 0f
        if (!ValueAnimator.areAnimatorsEnabled()) {
            focusStrength = target
            invalidate()
            return
        }
        focusAnimator = ValueAnimator.ofFloat(focusStrength, target).apply {
            duration = 120L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { focusStrength = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        focusAnimator?.cancel()
        focusAnimator = null
        focusStrength = 0f
        super.onDetachedFromWindow()
    }
}

/** Carries the inner selection's luminous surface while its outer glass is drawn by GL. */
class MusicDropletOverlay @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    val drop = RectF()
    var strength = 0f
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheen = LinearGradient(0f, 0f, 0f, dp(32f),
        intArrayOf(0x38FFFFFF, 0x10FFFFFF), null, Shader.TileMode.CLAMP)

    override fun onDraw(canvas: Canvas) {
        if (strength <= 0f || drop.isEmpty) return
        canvas.save()
        canvas.translate(drop.left, drop.top)
        fill.shader = sheen
        fill.alpha = (strength * 255).toInt()
        val radius = minOf(drop.width(), drop.height()) * .5f
        canvas.drawRoundRect(0f, 0f, drop.width(), drop.height(), radius, radius, fill)
        canvas.restore()
    }
}
