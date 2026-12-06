package com.carter.glasslauncher.gl

import android.graphics.Bitmap
import kotlin.math.floor

/** Small CPU copy of the existing broad blur; reflections need no extra GPU samples. */
internal class GlassEnvironment(bitmap: Bitmap, sharp: Bitmap) {
    private val width = bitmap.width
    private val height = bitmap.height
    private val pixels = IntArray(width * height).also {
        bitmap.getPixels(it, 0, width, 0, 0, width, height)
    }
    // The diffuse environment loses narrow saturated features. A small independent
    // color map preserves those hues for the polished rim (e.g. a nearby blue track).
    private val accentWidth = minOf(192, sharp.width)
    private val accentHeight = maxOf(1, sharp.height * accentWidth / sharp.width)
    private val accents = IntArray(accentWidth * accentHeight).also { colors ->
        val small = Bitmap.createScaledBitmap(sharp, accentWidth, accentHeight, true)
        small.getPixels(colors, 0, accentWidth, 0, 0, accentWidth, accentHeight)
        if (small !== sharp) small.recycle()
    }

    /** Bilinear sampling avoids jumps as a moving panel crosses the blur's texel grid. */
    fun sample(u: Float, v: Float, result: FloatArray, offset: Int) =
        sampleMap(pixels,width,height,u,v,result,offset)

    fun sampleAccent(u: Float, v: Float, result: FloatArray, offset: Int) =
        sampleMap(accents,accentWidth,accentHeight,u,v,result,offset)

    private fun sampleMap(pixels:IntArray,width:Int,height:Int,u:Float,v:Float,result:FloatArray,offset:Int) {
        val x = u.coerceIn(0f, 1f) * (width - 1)
        val y = v.coerceIn(0f, 1f) * (height - 1)
        val x0 = floor(x).toInt(); val y0 = floor(y).toInt()
        val x1 = (x0 + 1).coerceAtMost(width - 1)
        val y1 = (y0 + 1).coerceAtMost(height - 1)
        val fx = x - x0; val fy = y - y0
        for (channel in 0..2) {
            val shift = 16 - channel * 8
            fun value(px: Int, py: Int) = ((pixels[py * width + px] ushr shift) and 255) / 255f
            val top = value(x0, y0) * (1f - fx) + value(x1, y0) * fx
            val bottom = value(x0, y1) * (1f - fx) + value(x1, y1) * fx
            result[offset + channel] = top * (1f - fy) + bottom * fy
        }
    }
}
