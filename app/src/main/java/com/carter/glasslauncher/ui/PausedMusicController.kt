package com.carter.glasslauncher.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.RectF
import android.opengl.GLSurfaceView
import android.view.KeyEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.RelativeLayout
import com.carter.glasslauncher.gl.*
import kotlinx.coroutines.*
import com.carter.glasslauncher.ui.view.PausedMusicView
import com.carter.glasslauncher.ui.view.SegmentedNav

/** Paused audio keeps a quiet, resumable light next to Home without retaining audio capture. */
class PausedMusicController(
    private val root:View,private val nav:SegmentedNav,private val renderer:GlassRenderer,
    private val surface:GLSurfaceView,private val resume:()->Boolean,
    private val onLightTransfer:(Float,MusicWaveFrame)->Unit
){
    val button=PausedMusicView(root.context)
    private val parent=nav.parent as RelativeLayout
    private val density=root.resources.displayMetrics.density
    private val host=RectF()
    private val position=IntArray(2);private val rootPosition=IntArray(2)
    private var state:MusicPlaybackObserver.Playing?=null
    private var colors=MusicWaveFrame(color=0xFF469DE1.toInt(),secondary=0xFF896FDC.toInt(),tertiary=0xFF5BCCB1.toInt())
    private var colorJob:Job?=null
    private var progress=0f
    private var expansion=0f
    /** Visual size of the play control; follows [expansion] through a spring. */
    private var opening=0f
    private var waitingForPill=false
    private var suspended=false
    private var flight:ValueAnimator?=null
    private var morph:ValueAnimator?=null
    private var awaitingPlayback=false
    /** Fired once when a returning ball has fused back into the pill (or is gone), so the selector can leave. */
    var onReattached:(()->Unit)?=null
    val isOut:Boolean get()=progress>0f
    /** Keeps the paused light alive at 30 fps, only while the ball is out. */
    private var life:android.animation.TimeAnimator?=null
    private var lastLifeFrame=0L
    private fun keepAlive(on:Boolean){
        if(!on || !ValueAnimator.areAnimatorsEnabled()){life?.cancel();life=null;if(!on)renderer.pausedLightTime=0f;return}
        if(life!=null)return
        life=android.animation.TimeAnimator().apply{
            setTimeListener{_,total,_->
                if(total-lastLifeFrame<33L)return@setTimeListener
                lastLifeFrame=total
                renderer.pausedLightTime+=.033f
                surface.requestRender()
            };start()
        }
    }
    private fun reattached(){val callback=onReattached;onReattached=null;callback?.invoke()}
    private val retry=Runnable{awaitingPlayback=false;button.isEnabled=canPlay()}
    init{
        // A few dp of headroom so the open spring's overshoot is not clipped.
        parent.addView(button,RelativeLayout.LayoutParams((116f*density).toInt(),(42f*density).toInt()))
        button.visibility=View.GONE
        button.setOnClickListener{
            if(expansion<.999f) expand(true)
            else if(canPlay() && !awaitingPlayback){
                if(resume()){
                    awaitingPlayback=true;button.isEnabled=false
                    root.removeCallbacks(retry);root.postDelayed(retry,1500)
                }
            }
        }
        button.onFocusChangeListener=View.OnFocusChangeListener{_,focused->
            if(!focused)expand(false)
        }
        button.setOnKeyListener{_,key,event->
            if(event.action!=KeyEvent.ACTION_DOWN)false else when(key){
                KeyEvent.KEYCODE_DPAD_RIGHT->{expand(false);nav.focusSegment(0);true}
                KeyEvent.KEYCODE_DPAD_LEFT->true
                KeyEvent.KEYCODE_DPAD_DOWN->{expand(false);nav.onMusicDown?.invoke()==true}
                KeyEvent.KEYCODE_BACK->if(expansion>0f){expand(false);true}else false
                else->false
            }
        }
        nav.onSegmentLeft={focus()}
        parent.addOnLayoutChangeListener{_,l,t,r,b,ol,ot,or,ob->
            if(r-l!=or-ol || b-t!=ob-ot)if(progress>0f)render()
        }
    }
    private fun canPlay():Boolean=state?.let{!it.isPlaying && it.actions and
        (android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PLAY_PAUSE)!=0L}==true
    fun onState(next:MusicPlaybackObserver.Playing?,wave:MusicWaveFrame,waitForPill:Boolean){
        val wasPaused=state?.isPlaying==false
        val trackChanged=state?.packageName!=next?.packageName || state?.title!=next?.title || state?.artwork!==next?.artwork
        state=next
        root.removeCallbacks(retry);awaitingPlayback=false
        if(next==null){stop();return}
        if(!next.isPlaying){
            if(!wasPaused || trackChanged) {
                if(wave.amount>0f && !trackChanged)colors=wave
                else {
                    val defaults=com.carter.glasslauncher.util.MusicArtworkPalette.extract(null)
                    colors=wave.copy(color=defaults[0],secondary=defaults[1],tertiary=defaults[2])
                }
                colorJob?.cancel()
                if(trackChanged || wave.amount<=0f)colorJob=CoroutineScope(Dispatchers.Main.immediate).launch {
                    val palette=withContext(Dispatchers.Default) {
                        runCatching{com.carter.glasslauncher.util.MusicArtworkPalette.extract(next.artwork)}
                            .getOrElse{com.carter.glasslauncher.util.MusicArtworkPalette.extract(null)}
                    }
                    colors=colors.copy(color=palette[0],secondary=palette[1],tertiary=palette[2])
                    render()
                }
            }
            waitingForPill=waitForPill
            if(!suspended && !waitingForPill && progress<1f)animateTo(1f)
            if(progress>=1f)render()
        }else{
            colorJob?.cancel();waitingForPill=false;expand(false,immediate=true)
            if(progress>0f)animateTo(0f)
        }
    }
    fun pillReturned(){
        if(waitingForPill){waitingForPill=false;if(!suspended && state?.isPlaying==false)animateTo(1f)}
    }
    fun suspend(active:Boolean){
        suspended=active
        if(active){flight?.cancel();morph?.cancel();progress=0f;expansion=0f;opening=0f;render();reattached()}
        else if(state?.isPlaying==false && !waitingForPill)animateTo(1f)
    }
    fun focus():Boolean=button.visibility==View.VISIBLE && button.isFocusable && button.requestFocus()
    fun close():Boolean{if(expansion<=0f)return false;expand(false);return true}
    private fun animateTo(end:Float){
        flight?.cancel()
        if(!ValueAnimator.areAnimatorsEnabled()){progress=end;render();return}
        flight=ValueAnimator.ofFloat(progress,end).apply{
            duration=(PausedMusicMotion.DURATION_MS*kotlin.math.abs(end-progress)).toLong().coerceAtLeast(1)
            interpolator=LinearInterpolator()
            addUpdateListener{progress=it.animatedValue as Float;render()
                if(end<=0f && progress<REATTACH && renderer.pausedMusic.connected)reattached()}
            addListener(object:AnimatorListenerAdapter(){
                override fun onAnimationEnd(animation:Animator){if(progress<=0f){button.visibility=View.GONE;button.isFocusable=false;reattached()}}
            });start()
        }
    }
    private fun expand(open:Boolean,immediate:Boolean=false){
        morph?.cancel()
        val end=if(open)1f else 0f
        if(immediate || !ValueAnimator.areAnimatorsEnabled()){expansion=end;opening=end;render();return}
        // Retarget from the current visual size: a spring with a little bounce to
        // open, a critically damped one to retract (as the Dynamic Island does).
        val from=opening
        val spring=if(open)PausedMusicMotion.OPEN else PausedMusicMotion.CLOSE
        val ms=if(open)PausedMusicMotion.EXPAND_MS else PausedMusicMotion.COLLAPSE_MS
        morph=ValueAnimator.ofFloat(0f,1f).apply{
            duration=ms;interpolator=LinearInterpolator()
            addUpdateListener{
                val t=it.animatedFraction
                expansion=if(t>=1f)end else from+(end-from)*t
                opening=if(t>=1f)end else from+(end-from)*spring.step(t*ms/1000f)
                render()
            };start()
        }
    }
    private fun render(){
        root.getLocationInWindow(rootPosition);nav.getLocationInWindow(position)
        host.set((position[0]-rootPosition[0])-parent.translationX,(position[1]-rootPosition[1])-parent.translationY,
            (position[0]-rootPosition[0]+nav.width)-parent.translationX,(position[1]-rootPosition[1]+nav.height)-parent.translationY)
        val pose=PausedMusicMotion.frame(host.left,host.top,host.right,host.bottom,density,progress,opening,colors)
        renderer.pausedMusic=pose
        nav.setMusicSqueeze(pose.squish,pose.selector)
        if(state?.isPlaying==false)onLightTransfer(if(suspended)0f else progress,colors)
        parent.getLocationInWindow(position)
        button.translationX=host.left-PausedMusicMotion.GAP_DP*density-(button.width.takeIf{it>0}?:button.layoutParams.width)-(position[0]-rootPosition[0]-parent.translationX)
        button.translationY=host.centerY()-(button.height.takeIf{it>0}?:button.layoutParams.height)*.5f-(position[1]-rootPosition[1]-parent.translationY)
        button.compactDiameter=nav.height.toFloat()
        button.expansion=opening
        button.alpha=PausedMusicMotion.smooth((progress-.88f)/.12f)
        button.visibility=if(progress>0f && !suspended)View.VISIBLE else View.GONE
        button.isFocusable=progress>=.999f && state?.isPlaying==false && !suspended
        button.isEnabled=canPlay() && !awaitingPlayback
        keepAlive(progress>0f && !suspended)
        button.contentDescription=if(expansion>=.999f)"Play ${state?.title.orEmpty()}" else "Paused music: ${state?.title.orEmpty()}. Show play control"
        surface.requestRender()
    }
    fun stop(){
        root.removeCallbacks(retry);colorJob?.cancel();colorJob=null;flight?.cancel();morph?.cancel();flight=null;morph=null
        keepAlive(false)
        state=null;waitingForPill=false;awaitingPlayback=false;suspended=false;progress=0f;expansion=0f;opening=0f
        nav.setMusicSqueeze(0f,0f)
        reattached()
        button.isFocusable=false;button.visibility=View.GONE;renderer.pausedMusic=PausedMusicFrame();surface.requestRender()
    }
    private companion object {
        /** The returning ball's neck has re-formed and it is mostly fused: hand the light to the selector. */
        const val REATTACH=.40f
    }
}
