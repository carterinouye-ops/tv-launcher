package com.carter.glasslauncher.util

import android.graphics.Bitmap
import android.os.Build
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import kotlin.math.roundToInt

fun Drawable.toBitmapOrNull(maxSize: Int = 128): Bitmap? {
    if (this is BitmapDrawable && bitmap != null) return bitmap
    return try {
        synchronized(this) {
            // Palette work runs off the UI thread. A private drawable avoids changing
            // the bounds/state of the copy still attached to a visible ImageView.
            val source = constantState?.newDrawable()?.mutate() ?: this
            val oldBounds = source.copyBounds()
            val width = source.intrinsicWidth.coerceAtLeast(1)
            val height = source.intrinsicHeight.coerceAtLeast(1)
            val scale = minOf(1f, maxSize.coerceAtLeast(1).toFloat() / maxOf(width, height))
            val bmp = Bitmap.createBitmap((width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                source.setBounds(0, 0, canvas.width, canvas.height)
                source.draw(canvas)
                bmp
            } catch (error: Exception) {
                bmp.recycle()
                null
            } finally { source.bounds = oldBounds }
        }
    } catch (error: Exception) { null }
}

/** Blend [color] toward white/black by [ratio] (0 = original color, 1 = target). */
fun blendColor(color: Int, ratio: Float, towardWhite: Boolean): Int {
    val target = if (towardWhite) Color.WHITE else Color.BLACK
    val r = (Color.red(color) + (Color.red(target) - Color.red(color)) * ratio).roundToInt()
    val g = (Color.green(color) + (Color.green(target) - Color.green(color)) * ratio).roundToInt()
    val b = (Color.blue(color) + (Color.blue(target) - Color.blue(color)) * ratio).roundToInt()
    return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
}

/** Same colour at a different opacity. */
fun withAlpha(color: Int, alpha: Int): Int =
    Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

/**
 * A pixel-readable copy of this bitmap.
 *
 * Coil hands back Config.HARDWARE bitmaps by default on API 26+, and those throw from
 * getPixels() and from androidx.palette. That failure was being swallowed by a runCatching,
 * which silently stopped the background ever picking up a featured item's colour.
 */
fun Bitmap.toSoftware(): Bitmap =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && config == Bitmap.Config.HARDWARE) {
        copy(Bitmap.Config.ARGB_8888, false) ?: this
    } else {
        this
    }
