package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.media.session.PlaybackState
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.*
import com.carter.glasslauncher.ui.*
import com.carter.glasslauncher.ui.view.SegmentedNav
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Fixed-light snapshots expose brightness/geometry jumps; real presentations measure the morph. */
class PlayerFlowCheck : Instrumentation() {
    private var label="flow"
    private var quick=false
    private var captureNavigation=false
    private var compareSurface=false
    override fun onCreate(args:Bundle?){super.onCreate(args);label=args?.getString("label")?:label;quick=args?.getString("quick")=="true";captureNavigation=args?.getString("navigation")=="true";compareSurface=args?.getString("compareSurface")=="true";start()}
    private fun field(o:Any,n:String)=o.javaClass.getDeclaredField(n).apply{isAccessible=true}
    private fun shell(s:String)=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        .executeShellCommand(s).use{FileInputStream(it.fileDescriptor).bufferedReader().readText()}
    override fun onStart(){
        val report=JSONObject();val samples=JSONArray();val runs=JSONArray();var cleanup:(()->Unit)?=null
        try{
            val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(3500)
            val observer=field(a,"musicObserver").get(a) as MusicPlaybackObserver
            val player=field(a,"musicPlayer").get(a) as MusicPlayerController
            val renderer=field(a,"glassRenderer").get(a) as GlassRenderer
            val nav=a.findViewById<SegmentedNav>(R.id.nav)
            val surface=a.findViewById<GLSurfaceView>(R.id.gl_glass)
            val programs=JSONObject()
            val ready=CountDownLatch(1);var shaderError:Throwable?=null
            surface.queueEvent {
                try {
                    for(f in GlassRenderer::class.java.declaredFields.filter{it.name.endsWith("Program")}) {
                        f.isAccessible=true
                        val program=f.get(renderer) ?: continue
                        val id=program.javaClass.getDeclaredMethod("getId").apply{isAccessible=true}.invoke(program) as Int
                        check(id!=0){"Shader did not link: ${f.name}"};programs.put(f.name,id)
                    }
                    check(GLES20.glGetError()==GLES20.GL_NO_ERROR)
                }catch(t:Throwable){shaderError=t}finally{ready.countDown()}
            }
            check(ready.await(8,TimeUnit.SECONDS));shaderError?.let{throw it};report.put("linked_programs",programs)
            val original=nav.onWaveFrame
            val playback=MainActivity::class.java.getDeclaredMethod("onMusicPlayback",MusicPlaybackObserver.Playing::class.java).apply{isAccessible=true}
            val output=File(targetContext.externalMediaDirs.first(),"player-flow-$label").apply{mkdirs()}
            cleanup={surface.queueEvent{renderer.debugDisableSurfaceLight=false};runOnMainSync{player.close();nav.onWaveFrame=original;playback.invoke(a,null);observer.start{playback.invoke(a,it)}}}
            runOnMainSync{
                observer.stop()
                nav.onWaveFrame={f->original?.invoke(f.copy(time=1.3f,amount=1f,energy=.65f,bass=.8f,highs=.5f,
                    vocalPulse=.5f,bassPulse=.8f,highPulse=.4f,color=0xffef5441.toInt(),secondary=0xff2dced0.toInt(),tertiary=0xffb36bf3.toInt()))}
                playback.invoke(a,MusicPlaybackObserver.Playing("test.flow","Player flow preview","Fixed music light",null,true,PlaybackState.ACTION_PLAY_PAUSE))
            }
            Thread.sleep(1900)
            if(captureNavigation){
                val island=field(a,"musicIsland").get(a) as MusicIslandController
                var navigationReady=false
                for(i in 0 until 60){
                    runOnMainSync{navigationReady=island.hasMusicNavigation}
                    if(navigationReady)break
                    Thread.sleep(100)
                }
                check(navigationReady){"Music navigation did not finish its return/departure handoff"}
                runOnMainSync{island.focusNavigation(0)};Thread.sleep(1100)
                var mismatch:String?=null
                runOnMainSync{
                    @Suppress("UNCHECKED_CAST") val dots=field(island,"dots").get(island) as List<android.view.View>
                    check(dots.size==3)
                    check(dots.all{it.isShown && it.alpha>.9f && it.width>0 && it.width==it.height})
                    dots.forEachIndexed{i,dot->if((field(dot,"darkInk").get(dot) as Boolean)!=nav.usesDarkInk)mismatch="Music navigation icon $i differs from top-bar ink ${nav.usesDarkInk}"}
                }
                getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()?.let{b->
                    File(output,"music-navigation.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()
                }
                check(mismatch==null){mismatch!!}
                report.put("music_navigation_matches_top_bar",true)
                runOnMainSync{island.closeNavigation()};Thread.sleep(1000)
            }
            runOnMainSync{player.open()};Thread.sleep(1600)
            check(player.isActive)
            val geometry=field(player,"geometry")
            val apply=MusicPlayerController::class.java.getDeclaredMethod("apply",Float::class.javaPrimitiveType).apply{isAccessible=true}
            runOnMainSync{geometry.set(player,(geometry.get(player) as MusicPlayerFrame).copy(seed=0f))}
            for(p in if(quick)listOf(0f,.5799f,.5801f,1f) else listOf(0f,.2f,.4f,.56f,.5799f,.5801f,.62f,.76f,.9f,.9999f,1f)){
                runOnMainSync{apply.invoke(player,p)};Thread.sleep(180)
                val latch=CountDownLatch(1);var error=-1
                surface.queueEvent{GLES20.glFinish();error=GLES20.glGetError();latch.countDown()}
                check(latch.await(3,TimeUnit.SECONDS));check(error==0){"GL error $error"}
                val b=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()?:error("No screenshot")
                File(output,"pose-$p.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()
                samples.put(JSONObject().put("p",p).put("panel",JSONArray(listOf(renderer.panels[0].left,renderer.panels[0].top,renderer.panels[0].right,renderer.panels[0].bottom))))
            }
            // Compare the cropped wave against full-region rendering on the actual driver.
            // PixelCopy reads the presented GL surface, independent of native label fades.
            val quality=JSONArray()
            report.put("wave_crop_quality",quality)
            fun pixels():IntArray {
                val bitmap=Bitmap.createBitmap(surface.width,surface.height,Bitmap.Config.ARGB_8888)
                val done=CountDownLatch(1);var status=-1
                runOnMainSync{android.view.PixelCopy.request(surface,bitmap,{status=it;done.countDown()},android.os.Handler(a.mainLooper))}
                check(done.await(4,TimeUnit.SECONDS) && status==android.view.PixelCopy.SUCCESS){"PixelCopy failed: $status"}
                return IntArray(bitmap.width*bitmap.height).also{bitmap.getPixels(it,0,bitmap.width,0,0,bitmap.width,bitmap.height);bitmap.recycle()}
            }
            for(p in if(quick)listOf(.56f,.76f,1f) else listOf(.4f,.56f,.5799f,.5801f,.76f,.90f,1f)) {
                renderer.debugFullWaveRegion=true
                runOnMainSync{apply.invoke(player,p)};Thread.sleep(140);val full=pixels()
                renderer.debugFullWaveRegion=false
                surface.requestRender();Thread.sleep(140);val cropped=pixels()
                var maxDelta=0;var changed=0
                for(i in full.indices) {
                    if(full[i]!=cropped[i])changed++
                    for(shift in 0..16 step 8)maxDelta=maxOf(maxDelta,kotlin.math.abs(((full[i] ushr shift) and 255)-((cropped[i] ushr shift) and 255)))
                }
                quality.put(JSONObject().put("p",p).put("max_channel_delta",maxDelta).put("changed_pixels",changed))
                if(maxDelta>1) {
                    for((name,data) in listOf("full" to full,"cropped" to cropped)) {
                        val image=Bitmap.createBitmap(data,surface.width,surface.height,Bitmap.Config.ARGB_8888)
                        File(output,"wave-$name-$p.png").outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)}
                        image.recycle()
                    }
                }
                check(maxDelta<=1){"Wave crop changed visible pixels at $p: $maxDelta"}
            }
            report.put("wave_crop_quality",quality)
            val clockQuality=JSONArray()
            for(p in listOf(.12f,.24f,.4f,.5799f)) {
                renderer.debugGeneralPlayerClock=true
                runOnMainSync{apply.invoke(player,p)};Thread.sleep(140);val general=pixels()
                renderer.debugGeneralPlayerClock=false
                surface.requestRender();Thread.sleep(140);val specialized=pixels()
                var maxDelta=0;var changed=0
                for(i in general.indices) {
                    if(general[i]!=specialized[i])changed++
                    for(shift in 0..16 step 8)maxDelta=maxOf(maxDelta,kotlin.math.abs(((general[i] ushr shift) and 255)-((specialized[i] ushr shift) and 255)))
                }
                clockQuality.put(JSONObject().put("p",p).put("max_channel_delta",maxDelta).put("changed_pixels",changed))
                check(maxDelta<=1){"Player clock specialization changed the material at $p: $maxDelta"}
            }
            report.put("clock_specialization_quality",clockQuality)
            runOnMainSync{apply.invoke(player,1f);player.close()};Thread.sleep(1200)
            val layer=shell("dumpsys SurfaceFlinger --list").lineSequence().first{it.startsWith("SurfaceView - com.carter.glasslauncher/com.carter.glasslauncher.ui.MainActivity#")}.trim()
            val script=File(output,"latency.sh").apply{writeText("dumpsys SurfaceFlinger --latency '$layer'\n")}
            fun surfaceLight(enabled:Boolean) {
                val done=CountDownLatch(1)
                surface.queueEvent{renderer.debugDisableSurfaceLight=!enabled;done.countDown()}
                check(done.await(4,TimeUnit.SECONDS));surface.requestRender()
            }
            // Warm both wave targets and programs before recording the visible transition.
            for(enabled in if(compareSurface)listOf(false,true) else listOf(true)) {
                surfaceLight(enabled)
                runOnMainSync{player.open()};Thread.sleep(1700);runOnMainSync{player.close()};Thread.sleep(1400)
            }
            repeat(3){cycle->
                for(enabled in if(compareSurface)if(cycle%2==0)listOf(false,true)else listOf(true,false) else listOf(true)) {
                surfaceLight(enabled)
                for(open in listOf(true,false)){
                    shell("dumpsys SurfaceFlinger --latency-clear")
                    val started=System.nanoTime()
                    runOnMainSync{if(open)player.open() else player.close()}
                    Thread.sleep(if(open)1100 else 1000)
                    val ended=System.nanoTime()
                    val raw=shell("sh ${script.absolutePath}")
                    val times=raw.lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}
                        .mapNotNull{it[1].toLongOrNull()}.filter{it in started..ended && it<Long.MAX_VALUE}.distinct().sorted().toList()
                    val intervals=times.zipWithNext{l,r->(r-l)/1e6}
                    check(intervals.size>10){"Too few presentation samples"}
                    runs.put(JSONObject().put("cycle",cycle).put("surface_light",enabled).put("opening",open).put("intervals",JSONArray(intervals)).put("fps",1000/intervals.average()))
                    check(if(open)player.isActive else !player.isActive)
                }
                }
            }
            surfaceLight(true)
            // Closing before opening settles must leave no lingering player or tween.
            repeat(3){runOnMainSync{player.open()};Thread.sleep(240);runOnMainSync{player.close()};Thread.sleep(1100)
                check(!player.isActive && renderer.musicPlayer.progress==0f && renderer.playerTween==null)}
            report.put("passed",true).put("interrupted_openings",3)
            script.delete()
        }catch(t:Throwable){report.put("passed",false).put("error",t.stackTraceToString())}
        finally{runCatching{cleanup?.invoke()}}
        report.put("poses",samples).put("runs",runs)
        File(targetContext.externalMediaDirs.first(),"player-flow-$label.json").writeText(report.toString(2))
        finish(if(report.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",report.toString())})
    }
}
