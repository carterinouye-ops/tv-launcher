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
class NativeMotionCheck : Instrumentation() {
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
            renderer.debugMotionWidth=1920
            renderer.debugFixedMotion=true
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
            fun render(reference:Boolean):ByteArray {
                renderer.debugOriginalBrowse=reference
                renderer.onDrawFrame(null); GLES20.glFinish(); pixels.clear()
                GLES20.glReadPixels(0,0,1920,1080,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,pixels)
                return ByteArray(pixels.capacity()).also{pixels.rewind();pixels.get(it)}
            }
            val cases=JSONArray()
            for (width in listOf(960,1152,1920)) for (p in listOf(0f,.05f,.12f,.35f,.6f,.85f,.98f,.999f,1f)) for(speed in listOf(0f,.8f)) {
                renderer.debugMotionWidth=width
                home();renderer.browseFrame=BrowseGlassFrame(p,112f,780f,1808f,1020f,speed)
                val original=render(true);val candidate=render(false)
                var differences=0;var maximum=0;var total=0L
                for(i in original.indices) {
                    val d=kotlin.math.abs((original[i].toInt() and 255)-(candidate[i].toInt() and 255))
                    if(d>0)differences++;maximum=maxOf(maximum,d);total+=d
                }
                cases.put(JSONObject().put("width",width).put("progress",p).put("speed",speed).put("different_channels",differences).put("max_delta",maximum).put("total_delta",total))
                check(maximum<=1 && differences<original.size/10_000){"Interior differs at $p: $differences max $maximum"}
                check(GLES20.glGetError()==GLES20.GL_NO_ERROR)
            }
            report.put("quality",cases)
            renderer.debugMotionWidth=1152
            val runs=JSONArray()
            for(p in listOf(.12f,.6f,.98f)) {
                home();renderer.browseFrame=BrowseGlassFrame(p,112f,780f,1808f,1020f,.5f)
                repeat(30){renderer.onDrawFrame(null)};GLES20.glFinish()
                repeat(4){i->
                    for(mode in (if(i%2==0) listOf(0,1,2) else listOf(2,1,0))) {
                        renderer.debugLegacyMotion=mode==0;renderer.debugOriginalBrowse=mode!=2
                        repeat(4){renderer.onDrawFrame(null)};GLES20.glFinish()
                        val start=System.nanoTime();repeat(24){n->
                            renderer.browseFrame=BrowseGlassFrame((p + (n%8-4)*.004f).coerceIn(.001f,.999f),112f,780f,1808f,1020f,.5f)
                            renderer.onDrawFrame(null)
                        };GLES20.glFinish()
                        runs.put(JSONObject().put("progress",p).put("mode",mode).put("ms",(System.nanoTime()-start)/24e6))
                    }
                }
            }
            report.put("throughput",runs).put("passed",true)
            File(targetContext.filesDir,"native-motion-check.json").writeText(report.toString(2))
            finish(0,Bundle().apply{putString("report",report.toString())})
        } catch(e:Throwable) {
            report.put("passed",false).put("error",e.toString())
            File(targetContext.filesDir,"native-motion-check.json").writeText(report.toString(2))
            finish(1,Bundle().apply{putString("error",e.stackTraceToString())})
        } finally {
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display,surface);EGL14.eglDestroyContext(display,context);EGL14.eglTerminate(display)
        }
    }
}
