package com.carter.glasslauncher.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.TextClock
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Fixed numeral advances; the existing font, weight, tracking and glass shading stay intact. */
object ClockNumerals {
    private val timePattern = Regex("[0-9]{1,2}:[0-9]{2}")
    private val layouts = linkedMapOf<List<Any?>, Layout>()
    data class Style(val width: Int, val height: Int, val size: Float,
        val typeface: android.graphics.Typeface?, val scale: Float, val tracking: Float,
        val flags: Int, val features: String?, val variations: String?, val baseline: Int,
        val digitWidth: Int, val colonWidth: Int)
    data class Layout(val text: String, val style: Style, val paint: TextPaint,
        val origins: IntArray, val widths: IntArray, val groups: FloatArray) {
        fun bitmap(index: Int): Bitmap {
            val w = widths[index]
            return Bitmap.createBitmap(w, style.height, Bitmap.Config.ARGB_8888).also {
                // Inter substitutes a raised colon between digits. Keep that context,
                // and its original proportional figures (the tabular 1 adds a foot).
                val start = paint.getRunAdvance(text, 0, text.length, 0, text.length, false, index)
                val end = paint.getRunAdvance(text, 0, text.length, 0, text.length, false, index + 1)
                val left = (w - (end - start)) / 2f
                // Shape the complete run: a partial drawTextRun can omit contextual
                // substitutions despite having the surrounding characters available.
                Canvas(it).apply {
                    clipRect(left, 0f, left + end - start, style.height.toFloat())
                    drawText(text, left - start, style.baseline.toFloat(), paint)
                }
            }
        }
    }

    fun layout(view: TextClock): Layout? {
        val text = view.text.toString()
        if (!text.matches(timePattern)) return null
        val width = view.width; val height = view.height
        if (width <= 0 || height <= 0) return null
        val hour = text.substringBefore(':')
        val key = listOf(width, height, hour, view.typeface, view.textScaleX,
            view.letterSpacing, view.paintFlags, view.fontFeatureSettings, view.fontVariationSettings, view.includeFontPadding,
            view.compoundPaddingLeft, view.compoundPaddingTop, view.compoundPaddingRight,
            view.compoundPaddingBottom, view.resources.configuration.fontScale,
            view.resources.displayMetrics.density)
        layouts[key]?.let { return arrange(text, it.paint, it.style, width, view.compoundPaddingLeft,
            width - view.compoundPaddingLeft - view.compoundPaddingRight) }
        val paint = TextPaint(view.paint).apply {
            color = android.graphics.Color.WHITE
            // Preserve TextClock's own features, including its raised clock colon.
        }
        val availableWidth = width - view.compoundPaddingLeft - view.compoundPaddingRight
        val availableHeight = height - view.compoundPaddingTop - view.compoundPaddingBottom
        val sp = view.resources.displayMetrics.scaledDensity
        val sample = "$hour:88"
        fun hourWidth(index: Int): Int =
            (paint.getRunAdvance(sample, 0, sample.length, 0, sample.length, false, index + 1) -
                paint.getRunAdvance(sample, 0, sample.length, 0, sample.length, false, index)).roundToInt()
        // Fit the size with the minutes at their widest figure, so the clock never resizes
        // as the minutes change; arrange() then spaces the actual figures as the font does.
        var measured: StaticLayout? = null
        for (size in 300 downTo 64) {
            paint.textSize = (size * sp).roundToInt().toFloat()
            val candidate = StaticLayout.Builder.obtain(sample, 0, sample.length, paint,
                availableWidth).setIncludePad(view.includeFontPadding).build()
            val dw = digitAdvance(paint)
            val cw = colonAdvance(paint)
            if (candidate.lineCount == 1 && candidate.height <= availableHeight &&
                (hour.indices.sumOf { hourWidth(it) }) + dw * 2 + cw <= availableWidth) {
                measured = candidate; break
            }
        }
        val line = measured ?: return null
        val baseline = view.compoundPaddingTop + (availableHeight - line.height) / 2 + line.getLineBaseline(0)
        val style = Style(width, height, paint.textSize, paint.typeface, paint.textScaleX,
            paint.letterSpacing, paint.flags, paint.fontFeatureSettings, paint.fontVariationSettings,
            baseline, digitAdvance(paint), colonAdvance(paint))
        return arrange(text, paint, style, width, view.compoundPaddingLeft, availableWidth).also {
            if (layouts.size >= 2) layouts.remove(layouts.keys.first())
            layouts[key] = it
        }
    }

    /**
     * Sets every figure at its own kerned advance, as the font spaces it. The size above is
     * fitted for the widest minutes, so it never changes; only the spacing follows the digits.
     * (Equal-width minute cells left a narrow 1 floating in a wide slot: "11" looked spaced out.)
     */
    private fun arrange(text: String, paint: TextPaint, style: Style, width: Int, left: Int, available: Int): Layout {
        val colon = text.indexOf(':')
        // Round cumulative positions, not each advance, so rounding never adds up across figures.
        val stops = IntArray(text.length + 1) {
            paint.getRunAdvance(text, 0, text.length, 0, text.length, false, it).roundToInt()
        }
        val widths = IntArray(text.length) { stops[it + 1] - stops[it] }
        val x0 = left + (available - stops[text.length]) / 2
        val origins = IntArray(text.length) { x0 + stops[it] }
        val end = x0 + stops[text.length]
        val groups = floatArrayOf(origins[0].toFloat() / width, origins[colon].toFloat() / width,
            origins[colon + 1].toFloat() / width, end.toFloat() / width)
        return Layout(text, style, paint, origins, widths, groups)
    }

    private fun digitAdvance(paint: TextPaint): Int = ('0'..'9').maxOf {
        val context = "0${it}0"
        (paint.getRunAdvance(context, 0, 3, 0, 3, false, 2) -
            paint.getRunAdvance(context, 0, 3, 0, 3, false, 1)).roundToInt()
    }

    private fun colonAdvance(paint: TextPaint): Int =
        (paint.getRunAdvance("00:00", 0, 5, 0, 5, false, 3) -
            paint.getRunAdvance("00:00", 0, 5, 0, 5, false, 2)).roundToInt()

    /** Row-wise distance envelopes let unchanged numerals keep their expensive transforms. */
    class Cache {
        private data class Row(val sites: IntArray, val depths: FloatArray)
        private data class Glyph(val width: Int, val raw: FloatArray, val rows: Array<Row>)
        private data class GlyphKey(val char: Char, val width: Int, val pixels: Long)
        private var style: Style? = null
        private val glyphs = mutableMapOf<GlyphKey, Glyph>()
        var generated = 0
            private set

        fun clear() { glyphs.clear(); style = null }

        fun create(layout: Layout): ClockDistanceField.Field {
            if (style != layout.style) { glyphs.clear(); style = layout.style }
            // Retain only currently visible figures, rather than ten full numeral masks.
            generated = 0
            val keys = ArrayList<GlyphKey>(layout.text.length)
            for (i in layout.text.indices) {
                val bitmap = layout.bitmap(i)
                try {
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    var hash = -3750763034362895579L
                    for (pixel in pixels) hash = (hash xor (pixel ushr 24).toLong()) * 1099511628211L
                    val key = GlyphKey(layout.text[i], bitmap.width, hash)
                    keys += key
                    if (!glyphs.containsKey(key)) {
                        glyphs[key] = build(bitmap, pixels)
                        generated++
                    }
                } finally { bitmap.recycle() }
            }
            glyphs.keys.retainAll(keys.toSet())
            val w = layout.style.width; val h = layout.style.height
            val raw = FloatArray(w * h)
            val capacity = keys.sumOf { glyphs.getValue(it).width }
            val sites = IntArray(capacity); val depths = FloatArray(capacity)
            val edges = DoubleArray(capacity + 1)
            for (y in 0 until h) {
                var last = -1
                for (i in layout.text.indices) {
                    val row = glyphs.getValue(keys[i]).rows[y]
                    for (j in row.sites.indices) {
                        val q = row.sites[j] + layout.origins[i]
                        val d = row.depths[j]
                        var boundary = Double.NEGATIVE_INFINITY
                        while (last >= 0) {
                            val v = sites[last]
                            boundary = ((d.toDouble() + q.toDouble() * q) -
                                (depths[last].toDouble() + v.toDouble() * v)) / (2.0 * (q - v))
                            if (boundary > edges[last]) break
                            last--
                        }
                        last++
                        sites[last] = q; depths[last] = d
                        edges[last] = if (last == 0) Double.NEGATIVE_INFINITY else boundary
                        edges[last + 1] = Double.POSITIVE_INFINITY
                    }
                }
                var k = 0
                for (x in 0 until w) {
                    while (edges[k + 1] < x) k++
                    val dx = (x - sites[k]).toFloat()
                    raw[y * w + x] = sqrt(dx * dx + depths[k]) - .5f
                }
                // Interior depth and fractional coverage belong to each isolated glyph.
                for (i in layout.text.indices) {
                    val g = glyphs.getValue(keys[i])
                    for (x in 0 until g.width) {
                        val value = g.raw[y * g.width + x]
                        if (value < .5f) raw[y * w + layout.origins[i] + x] = value
                    }
                }
            }
            return ClockDistanceField.finish(w, h, raw, layout.groups)
        }

        private fun build(bitmap: Bitmap, pixels: IntArray): Glyph {
            val w = bitmap.width; val h = bitmap.height
            val inside = BooleanArray(pixels.size) { pixels[it] ushr 24 >= 128 }
            // A slanted numeral can reach its cell edge. Air just outside the cell
            // still bounds that stroke, exactly as it does in the full clock bitmap.
            val padded = BooleanArray((w + 2) * (h + 2))
            for (y in 0 until h) inside.copyInto(padded, (y + 1) * (w + 2) + 1, y * w, (y + 1) * w)
            val air = ClockDistanceField.distances(padded, w + 2, h + 2, false)
            val raw = FloatArray(pixels.size) {
                val alpha = (pixels[it] ushr 24) / 255f
                if (alpha > 0 && alpha < 1) .5f - alpha
                else if (inside[it]) -(air[(it / w + 1) * (w + 2) + it % w + 1] - .5f) else .5f
            }
            // Only the vertical pass is needed to construct each row's envelope.
            val vertical = FloatArray(pixels.size)
            for (x in 0 until w) {
                var nearest = -100_000
                for (y in 0 until h) {
                    if (inside[y * w + x]) nearest = y
                    vertical[y * w + x] = if (nearest < 0) 1e10f else ((y - nearest) * (y - nearest)).toFloat()
                }
                nearest = 100_000
                for (y in h - 1 downTo 0) {
                    if (inside[y * w + x]) nearest = y
                    if (nearest < h) vertical[y * w + x] = minOf(vertical[y * w + x], ((nearest - y) * (nearest - y)).toFloat())
                }
            }
            val rows = Array(h) { y ->
                val sites = IntArray(w); val depths = FloatArray(w); val edges = DoubleArray(w + 1)
                var last = -1
                for (q in 0 until w) {
                    val d = vertical[y * w + q]
                    if (d >= 1e10f) continue
                    var boundary = Double.NEGATIVE_INFINITY
                    while (last >= 0) {
                        val v = sites[last]
                        boundary = ((d.toDouble() + q.toDouble() * q) -
                            (depths[last].toDouble() + v.toDouble() * v)) / (2.0 * (q - v))
                        if (boundary > edges[last]) break
                        last--
                    }
                    last++; sites[last] = q; depths[last] = d
                    edges[last] = if (last == 0) Double.NEGATIVE_INFINITY else boundary
                    edges[last + 1] = Double.POSITIVE_INFINITY
                }
                Row(sites.copyOf(last + 1), depths.copyOf(last + 1))
            }
            return Glyph(w, raw, rows)
        }
    }
}
