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
import kotlin.math.sin

/** Home/navigation button carried out of the music island. The GL layer draws its glass. */
class MusicDotView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2FFFFFF.toInt(); style = Paint.Style.STROKE
        strokeWidth = dp(1.6f); strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val house = Path()

    init { isClickable = true; isFocusable = false; contentDescription = "Home and navigation" }

    override fun onDraw(canvas: Canvas) {
        val x = width * .5f; val y = height * .5f
        house.rewind()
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
        if (hasFocus()) canvas.drawCircle(x, y, width * .5f - dp(2f), paint)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }
}

/** Carries the inner selection's luminous surface while its outer glass is drawn by GL. */
class MusicDropletOverlay @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    val drop = RectF()
    var strength = 0f
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(.65f); color = 0x58FFFFFF
    }
    private val sheen = LinearGradient(0f, 0f, 0f, dp(32f),
        intArrayOf(0x38FFFFFF, 0x10FFFFFF), null, Shader.TileMode.CLAMP)

    override fun onDraw(canvas: Canvas) {
        if (strength <= 0f || drop.isEmpty) return
        canvas.save()
        canvas.translate(drop.left, drop.top)
        fill.shader = sheen
        fill.alpha = (strength * 255).toInt()
        rim.alpha = (strength * 88).toInt()
        val radius = minOf(drop.width(), drop.height()) * .5f
        canvas.drawRoundRect(0f, 0f, drop.width(), drop.height(), radius, radius, fill)
        canvas.drawRoundRect(.5f, .5f, drop.width() - .5f, drop.height() - .5f, radius, radius, rim)
        canvas.restore()
    }
}
