package com.carter.glasslauncher.util

import android.graphics.Bitmap
import android.graphics.Color
import androidx.palette.graphics.Palette
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Three stable, distinct cover colors, extracted off the UI thread once per artwork. */
internal object MusicArtworkPalette {
    fun extract(artwork: Bitmap?): IntArray {
        if (artwork == null || artwork.isRecycled) return intArrayOf(
            Color.rgb(70, 157, 225), Color.rgb(137, 111, 220), Color.rgb(91, 204, 177))
        val swatches = Palette.from(artwork).resizeBitmapArea(4096).maximumColorCount(24).generate().swatches
        fun score(swatch: Palette.Swatch): Float {
            val (_, saturation, lightness) = swatch.hsl
            val usable = 1f - (abs(lightness - .5f) / .42f).coerceIn(0f, 1f).pow(3)
            return sqrt(swatch.population.toFloat()) * (.08f + saturation * saturation) * usable
        }
        fun distance(a: Int, b: Int): Float {
            val red = (Color.red(a) - Color.red(b)) / 255f
            val green = (Color.green(a) - Color.green(b)) / 255f
            val blue = (Color.blue(a) - Color.blue(b)) / 255f
            return red * red + green * green + blue * blue
        }
        fun hueGap(a: Int, b: Int): Float {
            val ah = FloatArray(3).also { Color.colorToHSV(a, it) }[0]
            val bh = FloatArray(3).also { Color.colorToHSV(b, it) }[0]
            return min(abs(ah - bh), 360f - abs(ah - bh)) / 180f
        }
        val ranked = swatches.sortedByDescending(::score)
        val primary = ranked.firstOrNull()?.rgb ?: artwork.getPixel(artwork.width / 2, artwork.height / 2)
        val chosen = arrayListOf(primary)
        repeat(2) { index ->
            val alternate = ranked.filter { candidate ->
                candidate.hsl[2] in .10f.. .90f && chosen.all { distance(candidate.rgb, it) > .06f }
            }.maxByOrNull { candidate ->
                score(candidate) * (.35f + chosen.minOf { hueGap(candidate.rgb, it) }) *
                    chosen.minOf { distance(candidate.rgb, it) }.coerceAtMost(.5f)
            }?.rgb
            // A limited/monochrome cover gets two shades of its own hue, never random colors.
            val fallback = FloatArray(3).also { Color.colorToHSV(primary, it) }.let { hsv ->
                hsv[1] = if (index == 0) hsv[1] * .45f else (hsv[1] * .85f).coerceAtMost(1f)
                hsv[2] = if (index == 0) .95f else .52f
                Color.HSVToColor(hsv)
            }
            chosen.add(alternate ?: fallback)
        }
        return chosen.toIntArray()
    }
}
