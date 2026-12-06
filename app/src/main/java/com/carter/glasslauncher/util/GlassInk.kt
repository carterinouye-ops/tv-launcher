package com.carter.glasslauncher.util

/** Same hysteresis as navigation: readable ink without flickering between tones. */
internal object GlassInk {
    const val DARK_PRIMARY = 0xE6000000.toInt()
    const val DARK_SECONDARY = 0x99000000.toInt()

    fun useDark(luminance: Float, wasDark: Boolean): Boolean =
        luminance > if (wasDark) .52f else .62f
}
