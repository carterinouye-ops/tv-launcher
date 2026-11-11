package com.carter.glasslauncher.ui.view

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/** Surface focus light; artwork can add an edge, while GL glass owns its own contour. */
class AppFocusDrawable(radius: Float, strokeWidth: Float,
    private val emphasis: Float = 1f,
    private val drawOutline: Boolean = true) : Drawable() {
    /** Corner radius; settable so the light can follow a morphing shape. */
    var radius = radius
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    private val face = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth * 1.35f
    }
    private val faceBounds = RectF()
    private val edgeBounds = RectF()
    private val gradientMatrix = Matrix()
    private val lightFace = LinearGradient(0f, 0f, 0f, 1f,
        intArrayOf(emphasize(0x34FFFFFF), 0x00FFFFFF, emphasize(0x08000000)),
        floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP)
    private val shadedFace = LinearGradient(0f, 0f, 0f, 1f,
        intArrayOf(emphasize(0x22000000), emphasize(0x12000000), emphasize(0x08000000)),
        floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP)
    var lightGlass = false
        set(value) {
            if (field == value) return
            field = value
            face.shader = if (value) shadedFace else lightFace
            face.shader?.setLocalMatrix(gradientMatrix)
            invalidateSelf()
        }

    init {
        // Animate shader coordinates, not shader objects, as a glass control grows.
        face.shader = lightFace
        edge.shader = LinearGradient(0f, 0f, 0f, 1f,
            intArrayOf(emphasize(0xC4FFFFFF.toInt()), emphasize(0x38FFFFFF), emphasize(0x60FFFFFF)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onBoundsChange(bounds: Rect) {
        faceBounds.set(bounds)
        edgeBounds.set(faceBounds)
        edgeBounds.inset(edge.strokeWidth / 2f, edge.strokeWidth / 2f)
        gradientMatrix.setScale(1f, bounds.height().coerceAtLeast(1).toFloat())
        gradientMatrix.postTranslate(0f, bounds.top.toFloat())
        face.shader?.setLocalMatrix(gradientMatrix)
        edge.shader?.setLocalMatrix(gradientMatrix)
    }

    private fun emphasize(color: Int): Int =
        (((color ushr 24) * emphasis).toInt().coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)

    override fun draw(canvas: Canvas) {
        canvas.drawRoundRect(faceBounds, radius, radius, face)
        val insetRadius = (radius - edge.strokeWidth / 2f).coerceAtLeast(0f)
        if (drawOutline) canvas.drawRoundRect(edgeBounds, insetRadius, insetRadius, edge)
    }

    override fun setAlpha(alpha: Int) {
        face.alpha = alpha
        edge.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        face.colorFilter = colorFilter
        edge.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
