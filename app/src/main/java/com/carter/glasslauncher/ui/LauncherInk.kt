package com.carter.glasslauncher.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.carter.glasslauncher.R
import com.carter.glasslauncher.ui.view.GlassInkSymbol
import java.util.WeakHashMap

/** The top navigation owns the ink tone for all launcher glass controls and labels. */
internal object LauncherInk {
    var dark = false
    private val artwork = WeakHashMap<View, Boolean>()
    private val symbols = WeakHashMap<ImageView, Boolean>()
    // Subtrees that keep white ink regardless of the top bar (the entertainment page).
    private val alwaysLight = WeakHashMap<View, Boolean>()
    private val states = arrayOf(
        intArrayOf(-android.R.attr.state_enabled),
        intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused, android.R.attr.state_selected),
        intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused),
        intArrayOf(android.R.attr.state_enabled, android.R.attr.state_selected),
        intArrayOf()
    )
    private fun rgb(dark: Boolean) = if (dark) 0 else 0xFFFFFF
    private fun symbolColor(dark: Boolean) = if (dark) 0xE6000000.toInt() else 0xF2FFFFFF.toInt()

    /** Keeps [root] and everything inside it on white ink, whatever the top bar uses. */
    fun keepLight(root: View) { alwaysLight[root] = true }

    fun artworkText(view: TextView) {
        artwork[view] = true
        view.setTextColor((view.currentTextColor and 0xFF000000.toInt()) or 0xFFFFFF)
    }

    fun symbol(view: ImageView, light: Boolean = false) {
        if (light) { tintSymbol(view, false); return }
        symbols[view] = true
        tintSymbol(view, dark)
    }

    private fun tintSymbol(view: ImageView, dark: Boolean) {
        val symbolColor = symbolColor(dark)
        if (view.imageTintList?.defaultColor != symbolColor) {
            view.imageTintList = ColorStateList.valueOf(symbolColor)
            (view.background as? GradientDrawable)?.setColor(
                if (dark) 0xFFF5F5F5.toInt() else 0xFF13202D.toInt())
        }
    }

    fun text(view: TextView, light: Boolean = false) {
        if (artwork.containsKey(view) || view.id == R.id.clock_time) return
        val darkInk = dark && !light
        val rgb = rgb(darkInk)
        val previous = view.textColors
        if ((previous.defaultColor and 0xFFFFFF) == rgb &&
            states.all { (previous.getColorForState(it, previous.defaultColor) and 0xFFFFFF) == rgb }) return
        val colors = IntArray(states.size) { i ->
            val color = previous.getColorForState(states[i], previous.defaultColor)
            val sourceRgb = color and 0xFFFFFF
            val level = if (sourceRgb == 0 || sourceRgb == 0xFFFFFF) 255
                else maxOf(Color.red(color), Color.green(color), Color.blue(color))
            ((Color.alpha(color) * level / 255) shl 24) or rgb
        }
        view.setTextColor(ColorStateList(states, colors))
        if (view.shadowRadius > 0f) view.setShadowLayer(view.shadowRadius, view.shadowDx, view.shadowDy,
            if (darkInk) 0x33FFFFFF else 0x66000000)
    }

    fun apply(view: View, light: Boolean = false) {
        if (view.id == R.id.clock_time || view.id == R.id.tile_fallback) return
        val lightInk = light || alwaysLight.containsKey(view)
        val darkInk = dark && !lightInk
        if (view is GlassInkSymbol) view.setBackdropLuminance(if (darkInk) 1f else 0f)
        if (view is TextView) text(view, lightInk)
        if (view is ImageView && symbols.containsKey(view)) tintSymbol(view, darkInk)
        if (view is ViewGroup) for (i in 0 until view.childCount) apply(view.getChildAt(i), lightInk)
    }
}
