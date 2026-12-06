package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLES30
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.BrowseGlassFrame
import com.carter.glasslauncher.gl.MusicPlayerFrame
import com.carter.glasslauncher.gl.MusicWaveFrame
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.gl.GlShader
import com.carter.glasslauncher.util.ClockDistanceField
import com.carter.glasslauncher.util.StackBlur
import java.io.File
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONObject

/** Same-frame pixel comparison and bounded-cache accounting on the TV's actual GLES driver. */
class GlassEfficiencyCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject()
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val versions = IntArray(2)
        check(EGL14.eglInitialize(display, versions, 0, versions, 1))
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1); val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40,
            EGL14.EGL_SURFACE_TYPE,EGL14.EGL_PBUFFER_BIT,EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,
            EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,EGL14.EGL_DEPTH_SIZE,0,EGL14.EGL_STENCIL_SIZE,0,EGL14.EGL_NONE),
            0,configs,0,1,count,0) && count[0] > 0)
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,3,EGL14.EGL_NONE),0)
        val surface = EGL14.eglCreatePbufferSurface(display,configs[0],
            intArrayOf(EGL14.EGL_WIDTH,1920,EGL14.EGL_HEIGHT,1080,EGL14.EGL_NONE),0)
        check(EGL14.eglMakeCurrent(display,surface,surface,context))
        try {
            GlShader.cacheDirectory = File(targetContext.cacheDir,"gl-programs")
            val renderer = GlassRenderer()
            renderer.windowWidth=1920; renderer.windowHeight=1080; renderer.displayDensity=2f
            renderer.onSurfaceCreated(null,null); renderer.onSurfaceChanged(null,1920,1080)
            val decoded=BitmapFactory.decodeResource(targetContext.resources,R.drawable.wallpaper_canyon)
            val wallpaper=Bitmap.createScaledBitmap(decoded,1920,1080,true)
            renderer.setWallpaper(wallpaper,StackBlur.blurAndDarken(wallpaper,8,3,5,0),true)
            renderer.setPanelAssets(targetContext.assets.open("glass/canyon-glass-nav.png").use{BitmapFactory.decodeStream(it)},
                targetContext.assets.open("glass/canyon-glass-dock.png").use{BitmapFactory.decodeStream(it)})
            val mask=Bitmap.createBitmap(900,400,Bitmap.Config.ARGB_8888)
            Canvas(mask).drawText("8:08",20f,315f,Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.WHITE;textSize=340f})
            renderer.setMask(ClockDistanceField.create(mask))
            renderer.setClockRest(floatArrayOf(472f,124f,1448f,653f,510f,220f,1410f,620f))
            fun home(room:Float=0f) {
                renderer.browseFrame=null;renderer.homeMotion=room>0f&&room<1f;renderer.clockRoom=room
                renderer.clockRoomScale=.96f;renderer.clockRoomLift=-36f
                renderer.maskLeft=510f;renderer.maskTop=220f;renderer.maskRight=1410f;renderer.maskBottom=620f
                renderer.panels[0].apply{left=730f;top=60f;right=1189f;bottom=124f;cornerRadius=32f}
                renderer.panels[1].apply{left=472f;top=124f;right=1448f;bottom=653f;cornerRadius=36f;flatness=1f;maskAmount=1f}
                renderer.panels[2].apply{left=112f;top=780f;right=1808f;bottom=1020f;cornerRadius=60f;dynamic=false}
                for(i in 4..6)renderer.panels[i].apply{left=0f;right=0f;top=0f;bottom=0f;dynamic=false}
            }
            val pixels=ByteBuffer.allocateDirect(1920*1080*4)
            fun render(original:Boolean):ByteArray {
                renderer.debugOriginalResources=original
                repeat(2){renderer.onDrawFrame(null)}
                GLES20.glFinish(); pixels.clear()
                GLES20.glReadPixels(0,0,1920,1080,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,pixels)
                return ByteArray(pixels.capacity()).also{pixels.rewind();pixels.get(it)}
            }
            // A resized backing changes sampler-coordinate rounding, not light precision.
            // Require exact pixels everywhere else; accept <=1/255 in <0.01% of full-frame
            // channels for the compact wave, and report all differences explicitly.
            val cases=JSONArray()
            fun compare(name:String) {
                val baseline=render(true);val before=renderer.debugBackdropBytes();val clockBefore=renderer.debugClockBytes();val waveBefore=renderer.debugWaveBytes()
                val candidate=render(false);val after=renderer.debugBackdropBytes();val clockAfter=renderer.debugClockBytes();val waveAfter=renderer.debugWaveBytes()
                var differences=0;var maximum=0;var tested=0
                for(y in 0 until 1080)for(x in 0 until 1920){
                    val at=((1079-y)*1920+x)*4
                    for(c in 0..3){val d=kotlin.math.abs((baseline[at+c].toInt() and 255)-(candidate[at+c].toInt() and 255));if(d!=0)differences++;maximum=maxOf(maximum,d);tested++}
                }
                cases.put(JSONObject().put("name",name).put("different_channels",differences).put("maximum_delta",maximum)
                    .put("tested_channels",tested).put("cache_before_bytes",before).put("cache_after_bytes",after).put("clock_before_bytes",clockBefore).put("clock_after_bytes",clockAfter).put("wave_before_bytes",waveBefore).put("wave_after_bytes",waveAfter))
                check(if(waveBefore>0 && waveAfter<waveBefore) maximum<=1 && differences<=tested/10_000 else differences==0){"$name: $differences visible channels differ, maximum=$maximum"}
                check(GLES20.glGetError()==GLES20.GL_NO_ERROR){"$name: GLES error"}
            }
            home();compare("Home")
            renderer.panels[6].apply{left=630f;top=580f;right=1290f;bottom=752f;cornerRadius=40f}
            compare("Home with continue card")
            home(.5f);compare("Live clock while making room")
            home(1f);compare("Clock settled in room pose")
            home(); renderer.panels[1].maskAmount=0f;compare("Wide static panel fallback")
            for (time in listOf("1:11","10:00","11:59","23:59")) {
                mask.eraseColor(Color.TRANSPARENT)
                Canvas(mask).drawText(time,20f,315f,Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.WHITE;textSize=300f})
                renderer.setMask(ClockDistanceField.create(mask))
                home(.5f);compare("Live clock $time")
            }
            val samples=listOf(0f,.12f,.35f,.6f,.85f,.98f,1f,.82f,.42f)
            for((index,p) in samples.withIndex()) {
                home()
                val speed=if(index>6).8f else .4f
                renderer.browseFrame=BrowseGlassFrame(p,112f,780f,1808f,1020f,speed)
                compare("Swipe $index at $p")
            }
            home();renderer.panels[0].apply{left=0f;right=0f};renderer.panels[1].apply{left=0f;right=0f};renderer.panels[2].apply{left=0f;right=0f}
            compare("Empty static footprint")
            // Check reuse of the same single-pose storage while moving between endpoints.
            val referencePoses = ArrayList<ByteArray>()
            for (room in listOf(0f,1f,0f)) { home(room); referencePoses.add(render(true)) }
            for ((i,room) in listOf(0f,1f,0f).withIndex()) {
                home(room); val candidate=render(false)
                check(candidate.contentEquals(referencePoses[i])) { "Endpoint storage reuse differs at $room" }
            }
            for (p in listOf(.12f,.4f,.7f,.95f,1f)) for (time in listOf(0f,1.3f,7.9f)) {
                home()
                renderer.musicPlayer=MusicPlayerFrame(progress=p,left=730f,top=60f,right=1189f,bottom=124f,
                    expandedLeft=400f,expandedTop=60f,expandedRight=1520f,expandedBottom=990f,waveBottom=390f)
                renderer.musicWave=MusicWaveFrame(energy=.8f,time=time,color=0xFF1CEEFF.toInt(),amount=1f,
                    secondary=0xFFED20FF.toInt(),bass=.7f,vocalPulse=.6f,bassPulse=.4f)
                compare("Music wave $p at $time")
            }
            for (variant in 0..7) {
                home()
                val x=if(variant%2==0)730f else 620.5f
                val y=if(variant%3==0)60f else 64.5f
                val width=if(variant%2==0)459f else 680f
                renderer.musicPlayer=MusicPlayerFrame(progress=1f,left=x,top=y,right=x+width,bottom=y+64f,
                    expandedLeft=x,expandedTop=y,expandedRight=x+width,expandedBottom=732f,waveBottom=y+256f)
                renderer.musicWave=MusicWaveFrame(energy=(variant+1)/8f,time=variant*.843f,
                    color=if(variant%2==0)0xFFFF1919.toInt() else 0xFF0022FF.toInt(),amount=1f,
                    secondary=0xFF20FF20.toInt(),bass=(8-variant)/8f,vocalPulse=variant*.11f,bassPulse=.4f)
                compare("Resting music native/alternate layout $variant")
            }
            renderer.musicPlayer=MusicPlayerFrame();renderer.musicWave=MusicWaveFrame()
            // Exercise both wave targets without resetting between movement and rest.
            home()
            val player=MusicPlayerFrame(progress=.5f,left=730f,top=60f,right=1189f,bottom=124f,
                expandedLeft=730f,expandedTop=60f,expandedRight=1189f,expandedBottom=732f,waveBottom=316f)
            val wave=MusicWaveFrame(energy=.8f,time=1.3f,color=0xFFFF1919.toInt(),amount=1f,
                secondary=0xFF20FF20.toInt(),bass=.7f,vocalPulse=.6f,bassPulse=.4f)
            renderer.musicPlayer=player;renderer.musicWave=wave;render(true)
            renderer.musicPlayer=player.copy(progress=1f);val originalRest=render(true)
            val waveTotalBefore=renderer.debugWaveBytes()
            renderer.musicPlayer=player;render(false)
            renderer.musicPlayer=player.copy(progress=1f);val optimizedRest=render(false)
            var reuseDifferences=0;var reuseMaximum=0
            for(i in originalRest.indices){
                val delta=kotlin.math.abs((originalRest[i].toInt() and 255)-(optimizedRest[i].toInt() and 255))
                if(delta>0)reuseDifferences++
                reuseMaximum=maxOf(reuseMaximum,delta)
            }
            check(reuseMaximum<=1 && reuseDifferences<=originalRest.size/10_000){"Wave target reuse differs"}
            report.put("wave_target_reuse",JSONObject().put("passed",true)
                .put("original_bytes",waveTotalBefore).put("optimized_bytes",renderer.debugWaveBytes())
                .put("different_channels",reuseDifferences).put("maximum_delta",reuseMaximum))
            renderer.musicPlayer=MusicPlayerFrame();renderer.musicWave=MusicWaveFrame()
            report.put("endpoint_reuse_passed",true)
            report.put("pixel_cases",cases)
            // Throughput only: no UI compositor. Synchronization is outside each batch.
            home()
            renderer.homeMotion=true; renderer.clockRoom=.5f
            fun throughput(original:Boolean):Double {
                renderer.debugOriginalResources=original;repeat(4){renderer.onDrawFrame(null)};GLES20.glFinish()
                val started=System.nanoTime();repeat(30){renderer.onDrawFrame(null)};GLES20.glFinish()
                return (System.nanoTime()-started)/30e6
            }
            // Warm the governor before interleaving order to limit first-batch clock bias.
            repeat(200){renderer.onDrawFrame(null)}; GLES20.glFinish()
            val runs=JSONArray()
            repeat(8){ i ->
                val original:Double;val optimized:Double
                if(i%2==0){original=throughput(true);optimized=throughput(false)}
                else{optimized=throughput(false);original=throughput(true)}
                runs.put(JSONObject().put("original_ms",original).put("optimized_ms",optimized))
            }
            report.put("clock_throughput",runs)
            home()
            renderer.musicPlayer=MusicPlayerFrame(progress=1f,left=730f,top=60f,right=1189f,bottom=124f,
                expandedLeft=730f,expandedTop=60f,expandedRight=1189f,expandedBottom=732f,waveBottom=316f)
            renderer.musicWave=MusicWaveFrame(energy=.8f,time=1.3f,color=0xFF1CEEFF.toInt(),amount=1f,
                secondary=0xFFED20FF.toInt(),bass=.7f,vocalPulse=.6f,bassPulse=.4f)
            repeat(200){renderer.onDrawFrame(null)};GLES20.glFinish()
            val musicRuns=JSONArray()
            repeat(8){i ->
                val original:Double;val optimized:Double
                if(i%2==0){original=throughput(true);optimized=throughput(false)}
                else{optimized=throughput(false);original=throughput(true)}
                musicRuns.put(JSONObject().put("original_ms",original).put("optimized_ms",optimized))
            }
            report.put("music_throughput",musicRuns).put("passed",true)

            File(targetContext.filesDir,"glass-efficiency-check.json").writeText(report.toString(2))
            finish(0,Bundle().apply{putString("report",report.toString())})
        } catch(e:Throwable) {
            report.put("passed",false).put("error",android.util.Log.getStackTraceString(e))
            File(targetContext.filesDir,"glass-efficiency-check.json").writeText(report.toString(2))
            finish(1,Bundle().apply{putString("error",e.toString())})
        } finally {
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display,surface);EGL14.eglDestroyContext(display,context)
            // The live GLSurfaceView may share this display; leave its lifetime to Android.
        }
    }
}
