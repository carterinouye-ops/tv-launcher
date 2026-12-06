package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.ui.StreamingBrowserController
import java.io.File
import java.io.FileInputStream
import org.json.JSONArray
import org.json.JSONObject

/** Real-window presentation intervals, with action timestamps excluding idle/music frames. */
class MotionPlaybackCheck : Instrumentation() {
    private fun shell(command:String):String = uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().readText()
    }
    override fun onCreate(arguments:Bundle?) { super.onCreate(arguments);start() }
    override fun onStart() {
        val report=JSONObject();val runs=JSONArray()
        val worker=HandlerThread("FrameMetricsCheck").apply{start()}
        try {
            val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(5000)
            fun field(name:String):Any = MainActivity::class.java.getDeclaredField(name).apply{isAccessible=true}.get(a)!!
            val renderer=field("glassRenderer") as GlassRenderer
            val browser=field("streamingBrowser") as StreamingBrowserController
            val metrics=ArrayList<Double>()
            val listener=Window.OnFrameMetricsAvailableListener { _,frame,_-> synchronized(metrics){metrics.add(frame.getMetric(FrameMetrics.TOTAL_DURATION)/1e6)} }
            runOnMainSync{a.window.addOnFrameMetricsAvailableListener(listener,Handler(worker.looper))}
            val layer=shell("dumpsys SurfaceFlinger --list").lineSequence().first {
                it.startsWith("SurfaceView - ") && it.contains("com.carter.glasslauncher")
            }.trim()
            // Warm page holders, image uploads, shader programs and both endpoint caches.
            repeat(2){runOnMainSync{browser.open()};Thread.sleep(900);runOnMainSync{browser.close()};Thread.sleep(900)}
            val mask=GlassRenderer::class.java.getDeclaredField("currentMask").apply{isAccessible=true}.get(renderer) as? com.carter.glasslauncher.util.ClockDistanceField.Field
            val wallpaper=GlassRenderer::class.java.getDeclaredField("textureWidth").apply{isAccessible=true}.get(renderer)
            report.put("stroke",mask?.strokeRadiusPx).put("mask_width",mask?.distance?.width)
                .put("mask_rect_width",renderer.maskRight-renderer.maskLeft).put("texture_width",wallpaper)
            for((index,mode) in listOf(0,11,11,0,11,0).withIndex()) {
                renderer.debugLegacyMotion=mode==0 || mode==3;renderer.debugOriginalBrowse=mode==0
                renderer.debugNativeOffscreen=true
                renderer.debugFixedMotion=mode!=11
                renderer.debugMotionWidth=when(mode){7->1280;8->1600;9->960;10->1152;11->1152;else->1920}
                android.util.Log.i("MotionPlaybackCheck","mode=$mode run=$index")
                // Allocate a changed target outside measured transitions.
                (a.findViewById<android.opengl.GLSurfaceView>(com.carter.glasslauncher.R.id.gl_glass)).requestRender()
                Thread.sleep(120)
                for(open in listOf(true,false)) {
                    shell("dumpsys SurfaceFlinger --latency-clear")
                    synchronized(metrics){metrics.clear()}
                    val started=System.nanoTime()
                    runOnMainSync{if(open)browser.open() else browser.close()}
                    Thread.sleep(if(open)740 else 680)
                    val ended=System.nanoTime()
                    val raw=shell("sh /data/local/tmp/glass-latency.sh")
                    val uiRaw=shell("sh /data/local/tmp/glass-latency.sh native")
                    val uiTimes=uiRaw.lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}
                        .mapNotNull{it[1].toLongOrNull()}.filter{it in started..ended && it<Long.MAX_VALUE}.distinct().sorted().toList()
                    val uiIntervals=uiTimes.zipWithNext{left,right->(right-left)/1e6}
                    val times=raw.lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}
                        .mapNotNull{it[1].toLongOrNull()}.filter{it in started..ended && it<Long.MAX_VALUE}.distinct().sorted().toList()
                    val intervals=times.zipWithNext{left,right->(right-left)/1e6}
                    val native=synchronized(metrics){metrics.toList()}
                    runs.put(JSONObject().put("run",index).put("mode",mode).put("path",if(open)"open" else "close")
                        .put("surface_intervals_ms",JSONArray(intervals)).put("ui_duration_ms",JSONArray(native))
                        .put("first_present_ms",times.firstOrNull()?.let{(it-started)/1e6})
                        .put("raw_surface",raw).put("native_surface_intervals_ms",JSONArray(uiIntervals)).put("raw_native_surface",uiRaw))
                    Thread.sleep(200)
                }
            }
            runOnMainSync{a.window.removeOnFrameMetricsAvailableListener(listener)}
            renderer.debugLegacyMotion=false;renderer.debugOriginalBrowse=false
            report.put("runs",runs).put("passed",true)
            File(targetContext.filesDir,"motion-playback-check.json").writeText(report.toString(2))
            finish(0,Bundle().apply{putString("result","Playback measurement completed")})
        }catch(e:Throwable){
            report.put("passed",false).put("error",e.stackTraceToString()).put("runs",runs)
            File(targetContext.filesDir,"motion-playback-check.json").writeText(report.toString(2))
            finish(1,Bundle().apply{putString("error",e.stackTraceToString())})
        }finally{worker.quitSafely()}
    }
}
