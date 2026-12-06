package com.carter.glasslauncher.ui.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import com.carter.glasslauncher.R
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/** A quiet reflected focus light, below artwork and confined to the dock's inner edges. */
class DockReflectionView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Path()
    private val density = resources.displayMetrics.density
    private var animator: ValueAnimator? = null
    private var targetX = Float.NaN
    private var targetColor = Color.WHITE
    private var targetActive = false
    private var lightX = 0f
    private var amount = 0f
    private var lightColor = Color.WHITE

    init { isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun setTarget(x: Float, color: Int, active: Boolean, animate: Boolean = true) {
        val nextX = x.coerceIn(0f, width.toFloat())
        if (targetActive == active && targetColor == color &&
            (!active || abs(targetX - nextX) < 2f * density)) return
        val first = targetX.isNaN()
        targetX = nextX; targetColor = color; targetActive = active
        animator?.cancel()
        val fromX = if (first || amount == 0f) nextX else lightX
        val fromAmount = amount; val fromColor = lightColor
        val toAmount = if (active) 1f else 0f
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            lightX = nextX; lightColor = color; amount = toAmount
            animator = null; invalidate(); return
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (active) 280L else 180L
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener {
                val t = it.animatedValue as Float
                lightX = fromX + (nextX - fromX) * t
                amount = fromAmount + (toAmount - fromAmount) * t
                lightColor = blend(fromColor, color, t)
                invalidate()
            }
            start()
        }
    }

    fun clear() {
        animator?.cancel(); animator = null
        targetActive = false; amount = 0f; invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        outline.reset()
        val corner = resources.getDimension(R.dimen.dock_corner).coerceAtMost(minOf(w, h) * 0.5f)
        outline.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), corner, corner, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        if (amount <= 0f || width == 0 || height == 0) return
        val saved = canvas.save()
        canvas.clipPath(outline)
        val radius = 150f * density
        val reflected = blend(Color.WHITE, lightColor, 0.28f)
        fun edge(y: Float, alpha: Int) {
            val state = canvas.save()
            canvas.translate(lightX, y)
            canvas.scale(1f, 0.075f)
            val color = (reflected and 0x00ffffff) or ((alpha * amount).toInt() shl 24)
            paint.shader = RadialGradient(0f, 0f, radius, color, reflected and 0x00ffffff, Shader.TileMode.CLAMP)
            canvas.drawRect(-radius, -radius, radius, radius, paint)
            canvas.restoreToCount(state)
        }
        edge(3f * density, 52)
        edge(height - 3f * density, 32)
        canvas.restoreToCount(saved)
    }

    override fun onDetachedFromWindow() { clear(); super.onDetachedFromWindow() }

    private fun blend(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
}
