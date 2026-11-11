package com.carter.glasslauncher.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.carter.glasslauncher.gl.PausedMusicMotion
import com.carter.glasslauncher.util.dp
import com.carter.glasslauncher.util.GlassInk

/** Native, crisp glyphs only. The shared GL renderer supplies the morphing glass and light. */
class PausedMusicView(context: Context): View(context), GlassInkSymbol {
    var compactDiameter = dp(32f)
    var expansion = 0f
        set(value){field=value;invalidate()}
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply{color=0xFFFFFFFF.toInt();strokeWidth=dp(1.6f);strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
    private val path = Path()
    private var darkInk = false
    override fun setBackdropLuminance(luminance: Float) {
        val dark = GlassInk.useDark(luminance, darkInk)
        if (dark == darkInk) return
        darkInk = dark
        focusHighlight.lightGlass = dark
        paint.color = if (dark) GlassInk.DARK_PRIMARY else 0xFFFFFFFF.toInt()
        invalidate()
    }
    /** Focus lifts the surface without painting a second edge over the GL glass. */
    private val focusHighlight = AppFocusDrawable(dp(16f), dp(.9f), emphasis = 1.5f, drawOutline = false)
    private var focusStrength = 0f
    private var focusAnimator: android.animation.ValueAnimator? = null
    init {
        isClickable=true;isFocusable=false;defaultFocusHighlightEnabled=false
        contentDescription="Paused music. Show play control"
    }
    override fun onFocusChanged(focused:Boolean,direction:Int,previous:android.graphics.Rect?){
        super.onFocusChanged(focused,direction,previous)
        focusAnimator?.cancel()
        val target=if(focused)1f else 0f
        if(!android.animation.ValueAnimator.areAnimatorsEnabled()){focusStrength=target;invalidate();return}
        focusAnimator=android.animation.ValueAnimator.ofFloat(focusStrength,target).apply{
            duration=120L;interpolator=android.view.animation.DecelerateInterpolator()
            addUpdateListener{focusStrength=it.animatedValue as Float;invalidate()};start()
        }
    }
    override fun onDraw(canvas:Canvas){
        // [expansion] is already spring-shaped and may overshoot slightly; size follows it,
        // glyph fades use the clamped value.
        val grow=expansion.coerceAtLeast(0f)
        val p=grow.coerceAtMost(1f)
        val w=compactDiameter+(dp(PausedMusicMotion.EXPANDED_WIDTH_DP)-compactDiameter)*grow
        val h=compactDiameter+(maxOf(compactDiameter,dp(PausedMusicMotion.EXPANDED_HEIGHT_DP))-compactDiameter)*grow
        val left=width-w;val top=(height-h)*.5f
        if(focusStrength>0f){
            focusHighlight.setBounds(left.toInt(),top.toInt(),width,(top+h).toInt())
            focusHighlight.radius=h*.5f
            focusHighlight.alpha=(255f*.95f*focusStrength).toInt()
            focusHighlight.draw(canvas)
        }
        val x=width-compactDiameter*.5f;val y=height*.5f
        canvas.save();canvas.translate(x,y)
        val inkAlpha=if(darkInk)230f else 255f
        paint.style=Paint.Style.STROKE;paint.alpha=(inkAlpha*(1-p)).toInt()
        path.rewind();path.moveTo(-dp(3f),dp(4f));path.lineTo(-dp(3f),-dp(5f));path.lineTo(dp(5f),-dp(7f));path.lineTo(dp(5f),dp(2f))
        canvas.drawPath(path,paint);paint.style=Paint.Style.FILL
        canvas.drawOval(-dp(7f),dp(2f),-dp(1f),dp(6f),paint)
        canvas.drawOval(dp(1f),0f,dp(7f),dp(4f),paint)
        canvas.restore()
        if(p>0f){
            paint.alpha=(inkAlpha*p).toInt();paint.style=Paint.Style.FILL
            val playX=left+dp(27f);path.rewind()
            path.moveTo(playX-dp(4f),y-dp(6f));path.lineTo(playX+dp(6f),y);path.lineTo(playX-dp(4f),y+dp(6f));path.close()
            canvas.drawPath(path,paint)
            paint.textSize=dp(13f);paint.typeface=android.graphics.Typeface.create("sans-serif-medium",android.graphics.Typeface.NORMAL)
            canvas.drawText("Play",left+dp(47f),y-(paint.ascent()+paint.descent())*.5f,paint)
        }
        paint.alpha=inkAlpha.toInt()
    }
}
