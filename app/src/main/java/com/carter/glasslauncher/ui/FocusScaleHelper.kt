package com.carter.glasslauncher.ui

import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import com.carter.glasslauncher.util.dp

/** A centered, enlarged tile casts a soft shadow; its artwork stays fully opaque. */
object FocusScaleHelper {
    const val FOCUS_SCALE = 1.22f
    const val DURATION_MS = 200L
    const val REST_DIM = 1f
    private const val FOCUS_TRANSLATION_Z_DP = 14f
    private val settle = OvershootInterpolator(0.55f)
    private val release = DecelerateInterpolator()

    fun interpolator(focused: Boolean) = if (focused) settle else release
    fun duration(focused: Boolean) = if (focused) DURATION_MS else 160L
    fun lift(target: View, focused: Boolean) = if (focused) -target.dp(1f) else 0f

    /** Recycled holders must inherit their current focus appearance, not the old app's. */
    fun resetVisuals(target: View, glow: View? = null, border: View? = null) {
        target.animate().cancel()
        glow?.animate()?.cancel()
        border?.animate()?.cancel()
        val focused = target.hasFocus()
        target.scaleX = if (focused) FOCUS_SCALE else 1f
        target.scaleY = target.scaleX
        target.translationZ = if (focused) target.dp(FOCUS_TRANSLATION_Z_DP) else 0f
        target.translationY = lift(target, focused)
        target.alpha = 1f
        glow?.alpha = 0f
        border?.alpha = 0f
    }

    fun attach(target: View, onFocusChanged: ((Boolean) -> Unit)? = null) {
        target.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
            v.animate().cancel()
            val scale = if (hasFocus) FOCUS_SCALE else 1f
            // Elevation also draws above neighbours without reordering the dock's items.
            v.animate().scaleX(scale).scaleY(scale)
                .translationY(lift(v, hasFocus))
                .translationZ(if (hasFocus) v.dp(FOCUS_TRANSLATION_Z_DP) else 0f)
                .setDuration(duration(hasFocus)).setInterpolator(interpolator(hasFocus)).start()
            onFocusChanged?.invoke(hasFocus)
        }
    }
}
