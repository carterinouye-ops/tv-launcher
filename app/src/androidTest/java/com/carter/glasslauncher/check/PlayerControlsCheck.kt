package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.session.PlaybackState
import android.os.Bundle
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.View
import androidx.core.view.isVisible
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.ui.MusicPlayerController
import com.carter.glasslauncher.ui.MusicPlaybackObserver
import com.carter.glasslauncher.ui.view.AppFocusDrawable
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

class PlayerControlsCheck : Instrumentation() {
    override fun onCreate(arguments:Bundle?) {super.onCreate(arguments);start()}
    private fun shell(s:String)=uiAutomation.executeShellCommand(s).use{FileInputStream(it.fileDescriptor).bufferedReader().readText()}
    private fun screenshot(n:String){uiAutomation.takeScreenshot()?.let{b->File(targetContext.externalMediaDirs.first(),n).outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
    override fun onStart(){
        val result=JSONObject();val buttons=JSONArray()
        try{
            val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(4000)
            fun activityField(n:String)=MainActivity::class.java.getDeclaredField(n).apply{isAccessible=true}.get(a)!!
            val player=activityField("musicPlayer") as MusicPlayerController
            val renderer=activityField("glassRenderer") as GlassRenderer
            val surface=a.findViewById<GLSurfaceView>(R.id.gl_glass)
            fun playerField(n:String)=MusicPlayerController::class.java.getDeclaredField(n).apply{isAccessible=true}.get(player)
            val state=playerField("current") as? MusicPlaybackObserver.Playing
            runOnMainSync{
                if(state==null)player.bind(MusicPlaybackObserver.Playing("test.preview","Music controls preview","",null,true,
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SKIP_TO_NEXT))
                player.open()
            }
            result.put("preview_metadata",state==null)
            var expanded=false
            repeat(30){if(!expanded){Thread.sleep(150);runOnMainSync{expanded=(playerField("progress") as Float)>=.999f}}}
            check(expanded){"Player did not expand"}
            for(n in listOf("previous","toggle","next","close")){
                val v=playerField(n) as View
                if(!v.isEnabled){buttons.put(JSONObject().put("name",n).put("disabled",true));continue}
                runOnMainSync{check(v.requestFocus())};Thread.sleep(180)
                runOnMainSync{
                    val bounds=Rect();check(v.getGlobalVisibleRect(bounds))
                    check(v.hasFocus() && v.foreground is AppFocusDrawable && v.foreground.alpha==255){"$n highlighter missing"}
                    check(v.width==v.height){"$n is not circular"}
                    check(bounds.width()>=v.width-1 && bounds.height()>=v.height-1){"$n clipped"}
                    check(!v.defaultFocusHighlightEnabled){"$n retains default rectangle highlight"}
                    val expected=a.findViewById<com.carter.glasslauncher.ui.view.SegmentedNav>(R.id.nav).usesDarkInk
                    check(v.javaClass.getDeclaredField("darkInk").apply{isAccessible=true}.getBoolean(v)==expected)
                        {"$n ink differs from the top bar"}
                    buttons.put(JSONObject().put("name",n).put("diameter_px",v.width).put("focus_highlighter",true))
                }
                screenshot("player-control-$n.png")
            }
            // A session can lose skip/play capabilities while the remote is on that
            // button. Focus must stay on an available control inside the open player.
            runOnMainSync {
                val fixture=playerField("current") as MusicPlaybackObserver.Playing
                val previous=playerField("previous") as View
                val toggle=playerField("toggle") as View
                val close=playerField("close") as View
                try {
                    player.bind(fixture.copy(actions=PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_PREVIOUS))
                    check(previous.requestFocus())
                    player.bind(fixture.copy(actions=PlaybackState.ACTION_PLAY_PAUSE))
                    check(toggle.hasFocus()){"Losing skip capability moved focus out of the player"}
                    player.bind(fixture.copy(actions=0L))
                    check(close.hasFocus()){"Player with no transport actions lost its close control"}
                } finally { player.bind(fixture) }
            }
            result.put("capability_change_focus_retained",true)
            result.put("controls_match_top_bar_ink",true)
            val latch=CountDownLatch(1);var error=-1
            surface.queueEvent{error=GLES20.glGetError();latch.countDown()}
            check(latch.await(3,TimeUnit.SECONDS) && error==GLES20.GL_NO_ERROR){"GL error $error"}
            val bytes=renderer.debugPlayerControlBytes()
            check(bytes in 1..1_048_576){"Unexpected control capture size $bytes"}
            result.put("capture_bytes",bytes)
            shell("dumpsys SurfaceFlinger --latency-clear")
            val began=System.nanoTime();Thread.sleep(1200);val ended=System.nanoTime()
            val raw=shell("sh /data/local/tmp/glass-latency.sh")
            val times=raw.lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}
                .mapNotNull{it[1].toLongOrNull()}.filter{it in began..ended && it<Long.MAX_VALUE}.distinct().sorted().toList()
            result.put("expanded_surface_intervals_ms",JSONArray(times.zipWithNext{l,r->(r-l)/1e6}))
            runOnMainSync{(playerField("close") as View).performClick()};Thread.sleep(1300)
            check(!player.isActive){"Close control did not close player"}
            val closed=CountDownLatch(1);surface.queueEvent{closed.countDown()};check(closed.await(3,TimeUnit.SECONDS))
            check(renderer.debugPlayerControlBytes()==0L){"Control capture not released after close"}
            result.put("buttons",buttons).put("capture_released",true).put("passed",true)
            File(targetContext.filesDir,"player-controls-check.json").writeText(result.toString(2))
            finish(0,Bundle().apply{putString("report",result.toString())})
        }catch(e:Throwable){
            result.put("buttons",buttons).put("passed",false).put("error",e.stackTraceToString())
            File(targetContext.filesDir,"player-controls-check.json").writeText(result.toString(2))
            finish(1,Bundle().apply{putString("error",e.stackTraceToString())})
        }
    }
}
