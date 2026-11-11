package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.media.session.PlaybackState
import android.os.Bundle
import android.view.View
import com.carter.glasslauncher.R
import com.carter.glasslauncher.ui.*
import com.carter.glasslauncher.ui.view.SegmentedNav
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/** Actual player composition and presentation, driven by quiet/strong deterministic bands. */
class MusicPlayerTuningCheck : Instrumentation() {
    override fun onCreate(arguments:Bundle?){super.onCreate(arguments);start()}
    private fun field(o:Any,n:String)=o.javaClass.getDeclaredField(n).apply{isAccessible=true}.get(o)
    private fun shell(s:String)=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(s).use{FileInputStream(it.fileDescriptor).bufferedReader().readText()}
    override fun onStart(){
        val report=JSONObject();val runs=JSONArray();var cleanup:(()->Unit)?=null
        try{
            val activity=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(3500)
            val observer=field(activity,"musicObserver") as MusicPlaybackObserver
            val player=field(activity,"musicPlayer") as MusicPlayerController
            val nav=activity.findViewById<SegmentedNav>(R.id.nav)
            val originalWave=nav.onWaveFrame
            val renderer=field(activity,"glassRenderer")!!
            val surface=activity.findViewById<android.opengl.GLSurfaceView>(R.id.gl_glass)
            val storageSamples=ArrayList<List<Int>>()
            fun storage():List<Int>{
                val latch=java.util.concurrent.CountDownLatch(1);var sample=emptyList<Int>()
                surface.queueEvent{
                    sample=listOf((field(renderer,"waveTextures") as IntArray)[1],
                        (field(renderer,"waveTexWidths") as IntArray)[1],(field(renderer,"waveTexHeights") as IntArray)[1])
                    latch.countDown()
                }
                check(latch.await(3,java.util.concurrent.TimeUnit.SECONDS));return sample
            }
            val playback=MainActivity::class.java.getDeclaredMethod("onMusicPlayback",MusicPlaybackObserver.Playing::class.java).apply{isAccessible=true}
            var strong=false
            var holdPeak=false
            val dir=targetContext.externalMediaDirs.first()
            cleanup={runOnMainSync{player.close();nav.onWaveFrame=originalWave;playback.invoke(activity,null);observer.start{playback.invoke(activity,it)}}}
            runOnMainSync{
                observer.stop()
                nav.onWaveFrame={frame->
                    val t=frame.time
                    val pulse=if(!strong)0f else if(holdPeak)1f else kotlin.math.max(0f,kotlin.math.sin(t*10.68f))
                    originalWave?.invoke(frame.copy(energy=if(strong).35f+.55f*pulse else 0f,
                        bass=if(strong).15f+.8f*pulse else 0f, vocalPulse=pulse, bassPulse=pulse,
                        highs=if(strong).12f+.7f*pulse else 0f, highPulse=pulse))
                }
                playback.invoke(activity,MusicPlaybackObserver.Playing("test.wave","Music wave preview","Quiet / strong band comparison",null,true,PlaybackState.ACTION_PLAY_PAUSE))
            }
            Thread.sleep(2000)
            val layer=shell("dumpsys SurfaceFlinger --list").lineSequence().first{it.startsWith("SurfaceView - com.carter.glasslauncher/com.carter.glasslauncher.ui.MainActivity#")}.trim()
            val script=File(dir,"music-tuning-latency.sh").apply{writeText("dumpsys SurfaceFlinger --latency '$layer'\n")}
            fun shot(name:String){getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()?.let{b->File(dir,"music-tuning-$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
            for(expanded in listOf(false,true)){
                if(expanded){
                    runOnMainSync{player.open()}
                    var settled=false
                    repeat(40){if(!settled){Thread.sleep(100);runOnMainSync{settled=(field(player,"progress") as Float)>=.999f}}}
                    check(settled && player.isActive){"Expanded player did not settle"}
                    Thread.sleep(300)
                }
                for(loud in listOf(false,true)){
                    runOnMainSync{strong=loud};Thread.sleep(500)
                    val scene=(if(expanded)"large" else "pill")+if(loud) "-strong" else "-quiet"
                    repeat(2){
                        shell("dumpsys SurfaceFlinger --latency-clear")
                        val start=System.nanoTime();Thread.sleep(1500);val end=System.nanoTime()
                        val raw=shell("sh ${script.absolutePath}")
                        val times=raw.lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}.mapNotNull{it[1].toLongOrNull()}.filter{it in start..end && it<Long.MAX_VALUE}.distinct().sorted().toList()
                        check(times.size>=30){"No usable presentation samples for $scene"}
                        val intervals=times.zipWithNext{l,r->(r-l)/1e6}
                        runs.put(JSONObject().put("scene",scene).put("intervals_ms",JSONArray(intervals)).put("fps",1000/intervals.average()))
                    }
                    runOnMainSync{holdPeak=loud};Thread.sleep(120)
                    shot(scene)
                    runOnMainSync{holdPeak=false}
                    if(expanded)storageSamples.add(storage())
                }
            }
            runOnMainSync{
                for(name in listOf("previous","toggle","next","close")){
                    val button=field(player,name) as View
                    val bounds=android.graphics.Rect();check(button.getGlobalVisibleRect(bounds))
                    check(bounds.width()>=button.width-1 && bounds.height()>=button.height-1){"$name clipped"}
                }
                player.close()
            }
            Thread.sleep(1200);check(!player.isActive)
            check(storageSamples.size==2 && storageSamples[0]==storageSamples[1]){"Bass motion recreated wave storage: $storageSamples"}
            report.put("large_storage_quiet_and_thumping",JSONArray(storageSamples)).put("storage_reused_during_bass_hits",true)
            report.put("ui_pid",android.os.Process.myPid())
            report.put("controls_unclipped",true).put("player_closed",true).put("passed",true)
            script.delete()
        }catch(t:Throwable){report.put("passed",false).put("error",t.stackTraceToString())}
        finally{runCatching{cleanup?.invoke()}}
        report.put("runs",runs)
        File(targetContext.externalMediaDirs.first(),"music-player-tuning.json").writeText(report.toString(2))
        finish(if(report.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",report.optString("error","Music player presentation captured"))})
    }
}
