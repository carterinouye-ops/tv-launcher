package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.*
import com.carter.glasslauncher.ui.*
import com.carter.glasslauncher.ui.view.SegmentedNav
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/** Real MediaSession -> observer -> paused bubble -> explicit Play, on the TV renderer. */
class PausedMusicCheck:Instrumentation(){
    override fun onCreate(arguments:Bundle?){super.onCreate(arguments);start()}
    private fun field(o:Any,n:String)=o.javaClass.getDeclaredField(n).apply{isAccessible=true}.get(o)
    private fun shell(s:String)=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(s).use{FileInputStream(it.fileDescriptor).bufferedReader().readText()}
    override fun onStart(){
        val report=JSONObject();var cleanup:(()->Unit)?=null
        val dir=targetContext.externalMediaDirs.first()
        val session=MediaSession(targetContext,"Paused music bubble check")
        try{
            val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(2800)
            val observer=field(a,"musicObserver") as MusicPlaybackObserver
            val island=field(a,"musicIsland") as MusicIslandController
            val paused=field(island,"pausedMusic") as PausedMusicController
            val player=field(a,"musicPlayer") as MusicPlayerController
            val renderer=field(a,"glassRenderer") as GlassRenderer
            val nav=a.findViewById<SegmentedNav>(R.id.nav)
            val onPlayback=MainActivity::class.java.getDeclaredMethod("onMusicPlayback",MusicPlaybackObserver.Playing::class.java).apply{isAccessible=true}
            val adopt=MusicPlaybackObserver::class.java.getDeclaredMethod("adopt",List::class.java).apply{isAccessible=true}
            fun waitFor(label:String,ms:Long=7500,predicate:()->Boolean){
                val until=SystemClock.elapsedRealtime()+ms
                do{var ready=false;runOnMainSync{ready=predicate()};if(ready)return;Thread.sleep(20)}while(SystemClock.elapsedRealtime()<until)
                error("Timed out: $label")
            }
            fun shot(n:String){getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()?.let{b->File(dir,"paused-music-$n.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
            val actions=PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
            fun playback(playing:Boolean,supported:Long=actions){
                session.setPlaybackState(PlaybackState.Builder().setActions(supported)
                    .setState(if(playing)PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,0L,if(playing)1f else 0f).build())
            }
            var plays=0
            val art=Bitmap.createBitmap(96,96,Bitmap.Config.ARGB_8888)
            val canvas=android.graphics.Canvas(art);val paint=android.graphics.Paint()
            listOf(Color.rgb(35,80,220),Color.rgb(180,40,180),Color.rgb(25,195,150)).forEachIndexed{i,c->paint.color=c;canvas.drawRect(i*32f,0f,(i+1)*32f,96f,paint)}
            cleanup={runOnMainSync{observer.stop();session.release();player.stop();island.stop();onPlayback.invoke(a,null);observer.start{onPlayback.invoke(a,it)}}}
            runOnMainSync{
                observer.stop();island.stop()
                @Suppress("UNCHECKED_CAST") val packages=field(observer,"audioPackages") as MutableMap<String,Boolean>
                packages[targetContext.packageName]=true
                session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE,"Album light")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,"Paused music preview").putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART,art).build())
                session.setCallback(object:MediaSession.Callback(){override fun onPlay(){plays++;playback(true)}})
                playback(true)
                val callback:(MusicPlaybackObserver.Playing?)->Unit={onPlayback.invoke(a,it);Unit}
                MusicPlaybackObserver::class.java.getDeclaredField("listener").apply{isAccessible=true}.set(observer,callback)
                adopt.invoke(observer,listOf(MediaController(targetContext,session.sessionToken)))
            }
            waitFor("playing pill settled"){island.hasMusicNavigation && renderer.musicWave.amount>.9f}
            Thread.sleep(400)
            var colors=renderer.musicWave
            runOnMainSync{player.open()}
            waitFor("large player playing"){(field(player,"progress") as Float)>=.999f}
            runOnMainSync{colors=renderer.musicWave;playback(false)}
            waitFor("paused large light starts relaxing"){renderer.musicWave.motion<.98f && renderer.musicWave.motion>.05f}
            val early=renderer.musicWave.motion
            Thread.sleep(350)
            check(renderer.musicWave.amount>.9f && renderer.musicWave.motion<early){"Pause removed the large player's light or failed to relax"}
            waitFor("paused waves flatten"){renderer.musicWave.motion<=.001f}
            check(renderer.musicWave.amount>.9f){"Flat paused light disappeared"}
            shot("large-paused")
            runOnMainSync{player.close()}
            waitFor("close returns paused light to main pill"){!player.isActive}
            check(renderer.musicWave.amount>.9f && renderer.pausedMusic.transfer<=0f){"Light left before the selector returned"}
            report.put("large_pause_keeps_light",true).put("paused_waves_relax_to_flat",true).put("pill_keeps_light_until_selector_returns",true)
            val layer=shell("dumpsys SurfaceFlinger --list").lineSequence().first{it.startsWith("SurfaceView - com.carter.glasslauncher/com.carter.glasslauncher.ui.MainActivity#")}.trim()
            val script=File(dir,"paused-music-latency.sh").apply{writeText("dumpsys SurfaceFlinger --latency '$layer'\n")}
            shell("dumpsys SurfaceFlinger --latency-clear")
            // Closing the player already started an eject; restart it so the whole detach is observed.
            runOnMainSync{paused.suspend(true)}
            // The pill end holds on and is squeezed while the neck is loaded. Observe every
            // animation frame (polling from this thread can miss the ~125 ms hold).
            val selector=field(nav,"thumb") as View
            var heldSquish=0f;var heldScale=1f;var heldShift=0f
            val started=System.nanoTime();runOnMainSync{
                playback(false);paused.suspend(false)
                // Sample every display frame, whichever animator ends up driving the eject.
                val choreographer=android.view.Choreographer.getInstance()
                object:android.view.Choreographer.FrameCallback{override fun doFrame(nanos:Long){
                    val m=renderer.pausedMusic
                    if(m.connected && m.transfer>.30f && m.squish>heldSquish){heldSquish=m.squish;heldScale=selector.scaleY;heldShift=selector.translationY}
                    if(m.transfer<.999f || heldSquish<=0f)choreographer.postFrameCallback(this)
                }}.let{choreographer.postFrameCallback(it)}
            }
            waitFor("neck stretching"){renderer.pausedMusic.transfer>.6f}
            check(heldSquish>.02f){"Pill end was not squeezed while the neck held ($heldSquish)"}
            check(heldScale<.999f && heldShift>0f){"Selector did not follow the compressed glass"}
            shot("detaching")
            waitFor("paused bubble settled"){paused.button.isFocusable && renderer.pausedMusic.transfer>=.999f}
            val ended=System.nanoTime()
            val raw=shell("sh ${script.absolutePath}")
            val times=raw.lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}.mapNotNull{it[1].toLongOrNull()}.filter{it in started..ended && it<Long.MAX_VALUE}.distinct().sorted().toList()
            val intervals=times.zipWithNext{l,r->(r-l)/1e6}
            report.put("pause_transition_intervals_ms",JSONArray(intervals))
            check(plays==0){"Pause presentation auto-started music"}
            val pose=renderer.pausedMusic
            check(!pose.connected && pose.glow>.99f)
            check(kotlin.math.abs(pose.ry*2-nav.height)<.1f){"Bubble height differs from main pill"}
            report.put("matches_main_pill_height",true)
            check(listOf(pose.primary,pose.secondary,pose.tertiary)==listOf(colors.color,colors.secondary,colors.tertiary)){"Paused light changed the playing artwork colors"}
            val loc=IntArray(2);runOnMainSync{nav.getLocationInWindow(loc)}
            check(kotlin.math.abs(loc[0]-(pose.x+pose.rx)-10f*targetContext.resources.displayMetrics.density)<1f){"Bubble did not stay beside the main pill"}
            val waves=field(nav,"musicWaves")!!
            check(field(waves,"visualizer")==null){"Paused light retained audio capture"}
            // Prove the actual pixels glow, rather than checking only the color handoff.
            val lit=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()!!
            val litPose=renderer.pausedMusic
            runOnMainSync{renderer.pausedMusic=litPose.copy(glow=0f);a.findViewById<android.opengl.GLSurfaceView>(R.id.gl_glass).requestRender()}
            Thread.sleep(120)
            val unlit=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()!!
            var glowingPixels=0
            val scale=lit.width/a.findViewById<View>(R.id.root).width.toFloat()
            for(y in ((pose.y-pose.ry*.7f)*scale).toInt()..((pose.y+pose.ry*.7f)*scale).toInt())
                for(x in ((pose.x-pose.rx*.7f)*scale).toInt()..((pose.x+pose.rx*.7f)*scale).toInt()){
                    val c=lit.getPixel(x,y);val b=unlit.getPixel(x,y)
                    if(kotlin.math.abs(Color.red(c)-Color.red(b))+kotlin.math.abs(Color.green(c)-Color.green(b))+kotlin.math.abs(Color.blue(c)-Color.blue(b))>20)glowingPixels++
                }
            lit.recycle();unlit.recycle()
            check(glowingPixels>200){"Artwork light missing from rendered ball: $glowingPixels pixels"}
            report.put("rendered_glow_pixels",glowingPixels)
            runOnMainSync{renderer.pausedMusic=litPose;a.findViewById<android.opengl.GLSurfaceView>(R.id.gl_glass).requestRender()}
            Thread.sleep(120)
            shot("compact")
            // Step the real animator at one-third speed for a visual check of pinch and recovery.
            runOnMainSync{paused.suspend(true);paused.suspend(false)}
            val slow=field(paused,"flight") as android.animation.ValueAnimator
            runOnMainSync{slow.pause()}
            for(i in 0..60){
                runOnMainSync{slow.currentPlayTime=slow.duration*i/60}
                if(i in listOf(20,24,27,29,31,33,35,38,42))shot("slow-$i")
                Thread.sleep(55)
            }
            runOnMainSync{slow.end()}
            (field(nav,"thumb") as View).let{t->check(kotlin.math.abs(t.scaleY-1f)<.001f && kotlin.math.abs(t.scaleX-1f)<.001f && kotlin.math.abs(t.translationY)<.01f){"Selector squash did not recover"}}
            // Physics: the squeeze peaks while the neck is attached, the selector lags the glass, and both rest at zero.
            val peakGlass=(1..999).maxBy{PausedMusicMotion.frame(740f,60f,1180f,124f,2f,it/1000f,0f,colors).squish}
            val peakLens=(1..999).maxBy{PausedMusicMotion.frame(740f,60f,1180f,124f,2f,it/1000f,0f,colors).selector}
            val snap=(1..999).first{!PausedMusicMotion.frame(740f,60f,1180f,124f,2f,it/1000f,0f,colors).connected && it>300}
            check(peakGlass in snap-150..snap+40){"Squeeze peak is not tied to the neck snapping ($peakGlass vs $snap)"}
            check(peakLens>peakGlass){"Selector did not lag the glass"}
            report.put("selector_follows_glass_squash",true).put("slow_motion_review",true)
            runOnMainSync{nav.focusSegment(0)}
            sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            waitFor("remote focus on paused bubble"){paused.button.hasFocus()}
            sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("expanded play control"){(field(paused,"expansion") as Float)>=.999f}
            val buttonLocation=IntArray(2)
            runOnMainSync{paused.button.getLocationInWindow(buttonLocation)}
            check(kotlin.math.abs(buttonLocation[1]+paused.button.height*.5f-renderer.pausedMusic.y)<1.1f){"Native icon and glass centers differ"}
            report.put("native_glass_alignment",true)
            check(plays==0){"Opening the bubble sent Play"}
            check(paused.button.hasFocus())
            shot("expanded")
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitFor("Back closes play control"){(field(paused,"expansion") as Float)<=.001f}
            sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("reopen play control"){(field(paused,"expansion") as Float)>=.999f}
            sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("explicit play reaches session"){plays==1}
            waitFor("resumed light returns"){!renderer.pausedMusic.visible && island.hasMusicNavigation}
            check(plays==1)
            // Arriving Home with an already-paused session still gets the actual cover hues.
            runOnMainSync{island.stop();playback(false)}
            waitFor("already paused bubble"){paused.button.isFocusable}
            runOnMainSync{player.open()}
            waitFor("player open"){(field(player,"progress") as Float)>=.999f}
            check(!renderer.pausedMusic.visible && paused.button.visibility==View.GONE)
            runOnMainSync{player.close()}
            waitFor("paused bubble after large player"){!player.isActive && paused.button.isFocusable}
            // The bubble travels with Home, including an artwork update while Home is offscreen.
            val browser=field(a,"streamingBrowser") as StreamingBrowserController
            val restingY=renderer.pausedMusic.y
            runOnMainSync{browser.open()};Thread.sleep(1000)
            runOnMainSync{session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE,"Album light updated")
                .putString(MediaMetadata.METADATA_KEY_ARTIST,"Paused music preview").putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART,art).build())}
            Thread.sleep(250)
            check(kotlin.math.abs(renderer.pausedMusic.y-restingY)<1f){"Offscreen metadata update moved the bubble's resting geometry"}
            runOnMainSync{browser.close()};Thread.sleep(900)
            check(paused.button.visibility==View.VISIBLE)
            report.put("entertainment_page_handoff",true)
            // Warm, uninterrupted ejection and expansion samples exclude screenshot stalls.
            val presentation=JSONArray()
            fun sample(name:String,delay:Long,action:()->Unit){
                shell("dumpsys SurfaceFlinger --latency-clear")
                val start=System.nanoTime();runOnMainSync{action()};Thread.sleep(delay);val end=System.nanoTime()
                val rows=shell("sh ${script.absolutePath}").lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}
                    .mapNotNull{it[1].toLongOrNull()}.filter{it in start..end && it<Long.MAX_VALUE}.distinct().sorted().toList()
                val ds=rows.zipWithNext{l,r->(r-l)/1e6}
                check(ds.size>=12){"Too few presentation samples: $name"}
                presentation.put(JSONObject().put("scene",name).put("intervals_ms",JSONArray(ds)).put("fps",1000/ds.average()))
            }
            repeat(2){
                runOnMainSync{paused.suspend(true)};Thread.sleep(120)
                sample("eject",1230){paused.suspend(false)}
                runOnMainSync{nav.focusSegment(0);paused.focus()};Thread.sleep(150)
                sample("expand",440){paused.button.performClick()}
                sample("collapse",440){paused.close()}
            }
            report.put("warm_presentation",presentation)
            // Reverse while the light is moving, then settle a final pause.
            runOnMainSync{playback(true)};Thread.sleep(130)
            runOnMainSync{playback(false)};Thread.sleep(130)
            runOnMainSync{playback(true)};Thread.sleep(130)
            runOnMainSync{playback(false)}
            waitFor("rapid reversal settles"){paused.button.isFocusable && renderer.pausedMusic.transfer>=.999f}
            runOnMainSync{playback(false,0L)}
            waitFor("unsupported play disabled"){!paused.button.isEnabled}
            runOnMainSync{adopt.invoke(observer,emptyList<MediaController>())}
            waitFor("session removed clears bubble"){!renderer.pausedMusic.visible && paused.button.visibility==View.GONE}
            // Pure trajectory checks: both detach and expansion share exactly the same pose endpoints.
            val d=2f;val rect=floatArrayOf(740f,60f,1180f,124f)
            var previous:PausedMusicFrame?=null
            for(i in 1..1000){
                val f=PausedMusicMotion.frame(rect[0],rect[1],rect[2],rect[3],d,i/1000f,0f,colors)
                check(listOf(f.x,f.y,f.rx,f.ry,f.join).all{it.isFinite()} && f.rx>0 && f.ry>0)
                previous?.let{check(kotlin.math.abs(f.x-it.x)<3f && kotlin.math.abs(f.rx-it.rx)<3f){"Trajectory jumps"}}
                if(i>=220)check(kotlin.math.abs(f.rx-(rect[3]-rect[1])*.5f)<.01f && kotlin.math.abs(f.ry-(rect[3]-rect[1])*.5f)<.01f){"Detached endpoint swelled"}
                previous=f
            }
            val compact=previous!!;val expanded=PausedMusicMotion.frame(rect[0],rect[1],rect[2],rect[3],d,1f,1f,colors)
            check(kotlin.math.abs(compact.x+compact.rx-expanded.x-expanded.rx)<.01f){"Expanded control moved toward the pill"}
            script.delete()
            report.put("artwork_colors_retained",true).put("gap_dp",10).put("pause_releases_audio",true)
                .put("remote_focus_expand_back_play",true).put("explicit_play_commands",plays)
                .put("large_player_handoff",true).put("rapid_reversals",true).put("unsupported_play_disabled",true)
                .put("session_cleanup",true).put("continuous_geometry",true).put("fixed_size_endpoints",true).put("passed",true)
        }catch(t:Throwable){report.put("passed",false).put("error",t.stackTraceToString())}
        finally{runCatching{cleanup?.invoke()};runCatching{session.release()}}
        File(dir,"paused-music-check.json").writeText(report.toString(2))
        finish(if(report.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",report.optString("error","Paused music checks passed"))})
    }
}
