package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.graphics.*
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Bundle
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.*
import com.carter.glasslauncher.util.ClockDistanceField
import com.carter.glasslauncher.util.StackBlur
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.abs

/** Exact on-driver A/B pixels and asynchronous GPU batch queries; no UI or compositor timing claim. */
class GlassGpuCheck : Instrumentation() {
    private var arguments = Bundle()
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); this.arguments=arguments ?: Bundle(); start() }
    override fun onStart() {
        val report=JSONObject();val quality=JSONArray();val runs=JSONArray()
        val display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var surface=EGL14.EGL_NO_SURFACE;var context=EGL14.EGL_NO_CONTEXT
        try {
            val version=IntArray(2);check(EGL14.eglInitialize(display,version,0,version,1))
            val configs=arrayOfNulls<android.opengl.EGLConfig>(1);val count=IntArray(1)
            check(EGL14.eglChooseConfig(display,intArrayOf(EGL14.EGL_RENDERABLE_TYPE,0x40,
                EGL14.EGL_SURFACE_TYPE,EGL14.EGL_PBUFFER_BIT,EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,
                EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,EGL14.EGL_DEPTH_SIZE,0,EGL14.EGL_STENCIL_SIZE,0,EGL14.EGL_NONE),
                0,configs,0,1,count,0) && count[0]>0)
            context=EGL14.eglCreateContext(display,configs[0],EGL14.EGL_NO_CONTEXT,intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,3,EGL14.EGL_NONE),0)
            surface=EGL14.eglCreatePbufferSurface(display,configs[0],intArrayOf(EGL14.EGL_WIDTH,1920,EGL14.EGL_HEIGHT,1080,EGL14.EGL_NONE),0)
            check(EGL14.eglMakeCurrent(display,surface,surface,context))
            val extensions=GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty().split(' ')
            val eglExtensions=EGL14.eglQueryString(display,EGL14.EGL_EXTENSIONS).orEmpty()
            val debugBuild=targetContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            report.put("gpu",GLES20.glGetString(GLES20.GL_RENDERER)).put("gles",GLES20.glGetString(GLES20.GL_VERSION))
                .put("debug_build",debugBuild).put("egl_buffer_age_advertised",eglExtensions.contains("EGL_EXT_buffer_age"))
                .put("egl_partial_update_advertised",eglExtensions.contains("EGL_KHR_partial_update"))
            val renderer=GlassRenderer().apply { windowWidth=1920;windowHeight=1080;displayDensity=2f }
            renderer.onSurfaceCreated(null,null);renderer.onSurfaceChanged(null,1920,1080)
            val mask=Bitmap.createBitmap(900,400,Bitmap.Config.ARGB_8888)
            val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.WHITE;textSize=330f}
            Canvas(mask).drawText("8:08",20f,315f,paint)
            renderer.setMask(ClockDistanceField.create(mask))
            renderer.setClockRest(floatArrayOf(472f,124f,1448f,653f,510f,220f,1410f,620f))
            fun reset() {
                for(i in renderer.panels.indices)renderer.panels[i]=GlassPanel()
                // Production animations choose random profiles on entry. Keep their constructor
                // profile for cross-process golden frames without changing the app's animation code.
                for(name in listOf("previousInputProgress","previousWidgetTransfer","previousClockTransfer"))
                    GlassRenderer::class.java.getDeclaredField(name).apply{isAccessible=true}.setFloat(renderer,1f)
                renderer.browseFrame=null;renderer.musicFlight=null;renderer.musicFrame=MusicGlassFrame()
                renderer.musicPlayer=MusicPlayerFrame();renderer.musicWave=MusicWaveFrame();renderer.playerTween=null
                renderer.homeMotion=false;renderer.clockRoom=0f;renderer.musicNavigationExpansion=0f
                renderer.clockRoomScale=.96f;renderer.clockRoomLift=-36f
                renderer.maskLeft=510f;renderer.maskTop=220f;renderer.maskRight=1410f;renderer.maskBottom=620f
                renderer.panels[0]=GlassPanel(730f,60f,1189f,124f,32f,dynamic=true)
                renderer.panels[1]=GlassPanel(472f,124f,1448f,653f,36f,flatness=1f,maskAmount=1f)
                renderer.panels[2]=GlassPanel(112f,780f,1808f,1020f,60f)
                renderer.panels[3].dynamic=true
            }
            val controls=floatArrayOf(756f,244f,820f,308f,848f,244f,912f,308f,
                940f,244f,1004f,308f,1032f,244f,1096f,308f)
            fun player(p:Float=1f,time:Float=1.3f,alternate:Boolean=false) {
                renderer.musicPlayer=MusicPlayerFrame(progress=p,left=730f,top=60f,right=1189f,bottom=124f,
                    expandedLeft=if(alternate)400.5f else 730f,expandedTop=60f,
                    expandedRight=if(alternate)1520.5f else 1189f,expandedBottom=if(alternate)990f else 732f,
                    waveBottom=if(alternate)390.5f else 316f,controlRects=controls)
                renderer.musicWave=MusicWaveFrame(.8f,time,0xFF1CEEFF.toInt(),1f,0xFFED20FF.toInt(),.7f,.6f,.4f)
            }
            val fixtures=linkedMapOf<String,()->Unit>(
                "home" to {reset()},
                "continue" to {reset();renderer.panels[6]=GlassPanel(630f,580f,1290f,752f,40f)},
                "clock-room" to {reset();renderer.homeMotion=true;renderer.clockRoom=.5f},
                "clock-panel" to {reset();renderer.panels[1].maskAmount=.4f;renderer.panels[1].dynamic=true},
                "inputs-split" to {reset();renderer.panels[1].inputProgress=.45f;renderer.panels[1].dynamic=true},
                "inputs-open" to {reset();renderer.panels[1].inputProgress=1f;renderer.panels[1].dynamic=true},
                "widget-transfer" to {reset();renderer.panels[1].inputProgress=1f;renderer.panels[1].widgetTransfer=.55f;renderer.panels[1].dynamic=true},
                "music-neck" to {reset();renderer.musicFrame=MusicGlassFrame(true,1200f,92f,42f,28f,25f,phase=.4f);renderer.musicWave=MusicWaveFrame(.8f,1.3f,0xFF1CEEFF.toInt(),1f,0xFFED20FF.toInt(),.7f)},
                "music-bead" to {reset();renderer.musicFrame=MusicGlassFrame(false,1776f,92f,32f,32f,free=true,phase=1f);renderer.musicNavigationExpansion=.5f},
                "player-early" to {reset();player(.12f)},
                "player-opening" to {reset();player(.7f)},
                "player-before-material" to {reset();player(.76f)},
                "player-after-material" to {reset();player(.7601f)},
                "player-before-rest" to {reset();player(.9999f)},
                "player-settle" to {reset();player(.94f,7.9f)},
                "player-open" to {reset();player()},
                "player-alternate" to {reset();player(1f,7.9f,true)},
                "swipe-early" to {reset();renderer.browseFrame=BrowseGlassFrame(.12f,112f,780f,1808f,1020f,.4f)},
                "swipe-middle" to {reset();renderer.browseFrame=BrowseGlassFrame(.6f,112f,780f,1808f,1020f,.8f)},
                "swipe-late" to {reset();renderer.browseFrame=BrowseGlassFrame(.85f,112f,780f,1808f,1020f,.4f)},
                "browser-settled" to {reset();renderer.browseFrame=BrowseGlassFrame(1f,112f,780f,1808f,1020f)}
            )
            fun wallpaper(kind:Int):Bitmap {
                if(kind==0)return Bitmap.createScaledBitmap(BitmapFactory.decodeResource(targetContext.resources,R.drawable.wallpaper_canyon),1920,1080,true)
                val bitmap=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888)
                val canvas=Canvas(bitmap);val p=Paint()
                if(kind==1)for(y in 0 until 1080 step 48)for(x in 0 until 1920 step 48) {
                    p.color=if((x/48+y/48)%2==0)Color.rgb(3,7,18) else Color.rgb(250,244,233)
                    canvas.drawRect(x.toFloat(),y.toFloat(),(x+48).toFloat(),(y+48).toFloat(),p)
                } else {
                    p.shader=LinearGradient(0f,0f,1920f,1080f,intArrayOf(Color.WHITE,Color.CYAN,Color.MAGENTA,Color.BLACK),null,Shader.TileMode.CLAMP)
                    canvas.drawRect(0f,0f,1920f,1080f,p)
                }
                return bitmap
            }
            val pixels=ByteBuffer.allocateDirect(1920*1080*4)
            fun render(variant:Int):ByteArray {
                renderer.debugGpuVariant=variant
                repeat(2){renderer.onDrawFrame(null)}
                GLES20.glFinish();pixels.clear()
                GLES20.glReadPixels(0,0,1920,1080,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,pixels)
                check(GLES20.glGetError()==GLES20.GL_NO_ERROR){"GL error in variant $variant"}
                return ByteArray(pixels.capacity()).also{pixels.rewind();pixels.get(it)}
            }
            fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
            val production=arguments.getString("phase")=="production"
            val candidateFile=File(targetContext.filesDir,"glass-gpu-candidate-golden.json")
            val goldenFile=if(production)candidateFile else File(targetContext.filesDir,"glass-gpu-golden.json")
            val candidateGolden=JSONObject()
            val golden=if(production)JSONObject(goldenFile.readText()) else JSONObject()
            val exact=BooleanArray(4){true}
            val equivalent=BooleanArray(4){true}
            for(kind in 0..2) {
                sendStatus(0,Bundle().apply{putString("stage","pixels wallpaper $kind")})
                val wall=wallpaper(kind)
                renderer.setWallpaper(wall,StackBlur.blurAndDarken(wall,8,3,5,0),false)
                for((name,setup) in fixtures) {
                    setup()
                    val key="$kind/$name"
                    if(production) {
                        val actual=hash(render(3));check(actual==golden.getString(key)){"Production pixels changed: $key"}
                        quality.put(JSONObject().put("case",key).put("production_matches_tested_candidate",true))
                    } else {
                        val baseline=render(0);golden.put(key,hash(baseline))
                        for(variant in 1..3) {
                            val actual=render(variant);var different=0;var maximum=0
                            if(variant==3)candidateGolden.put(key,hash(actual))
                            for(i in actual.indices) {
                                val d=abs((actual[i].toInt()and 255)-(baseline[i].toInt()and 255))
                                if(d>0)different++;maximum=maxOf(maximum,d)
                            }
                            if(different>0)exact[variant]=false
                            // Shader specialization can move a quantization boundary by one code
                            // value. Reject any larger change or more than 16 of 8,294,400 channels.
                            if(maximum>1 || different>16)equivalent[variant]=false
                            quality.put(JSONObject().put("case",key).put("variant",variant).put("different_channels",different).put("maximum_delta",maximum))
                        }
                    }
                }
            }
            if(!production) {
                goldenFile.writeText(golden.toString());candidateFile.writeText(candidateGolden.toString())
            }
            report.put("pixel_cases",quality).put("exact_variants",JSONArray((1..3).filter{exact[it]}))
                .put("equivalent_variants",JSONArray((1..3).filter{equivalent[it]}))
            if(!production && arguments.getString("phase")!="quality") {
                check(debugBuild){"A/B requires the debug comparison build"}
                val supported=extensions.contains("GL_EXT_disjoint_timer_query")
                report.put("gpu_timer_supported",supported)
                val result=IntArray(1);val query=IntArray(1)
                if(supported)GLES30.glGenQueries(1,query,0)
                fun batch(name:String,variant:Int,round:Int):JSONObject {
                    renderer.debugGpuVariant=variant
                    repeat(8){renderer.onDrawFrame(null)};GLES20.glFinish()
                    if(supported)GLES20.glGetIntegerv(0x8FBB,result,0)
                    if(supported)GLES30.glBeginQuery(0x88BF,query[0])
                    val started=System.nanoTime();val frames=20
                    repeat(frames){n->
                        when(name) {
                            "clock-room" -> renderer.clockRoom=.42f+(n%8)*.012f
                            "swipe-middle" -> renderer.browseFrame=BrowseGlassFrame(.55f+(n%8)*.008f,112f,780f,1808f,1020f,.8f)
                            "player-open","player-opening" -> renderer.musicWave=renderer.musicWave.copy(time=1.3f+n/60f)
                        }
                        renderer.onDrawFrame(null)
                    }
                    if(supported)GLES30.glEndQuery(0x88BF)
                    GLES20.glFinish()
                    val wallMs=(System.nanoTime()-started)/frames/1e6
                    val item=JSONObject().put("scene",name).put("variant",variant).put("round",round).put("batch_wall_ms_per_frame",wallMs)
                    if(supported) {
                        GLES20.glGetIntegerv(0x8FBB,result,0);val disjoint=result[0]!=0
                        GLES30.glGetQueryObjectuiv(query[0],GLES30.GL_QUERY_RESULT_AVAILABLE,result,0)
                        val available=result[0]!=0
                        if(available) {
                            GLES30.glGetQueryObjectuiv(query[0],GLES30.GL_QUERY_RESULT,result,0)
                            val ns=result[0].toLong()and 0xffffffffL
                            val valid=!disjoint && ns>0 && ns<1_000_000_000L
                            item.put("gpu_valid",valid).put("gpu_disjoint",disjoint)
                            if(valid)item.put("gpu_ms_per_frame",ns/frames/1e6)
                        } else item.put("gpu_valid",false)
                    }
                    check(GLES20.glGetError()==GLES20.GL_NO_ERROR){"GPU batch failed"}
                    return item
                }
                for(name in listOf("clock-room","swipe-middle","player-opening","player-open")) {
                    sendStatus(0,Bundle().apply{putString("stage","GPU benchmark $name")})
                    fixtures.getValue(name)()
                    renderer.debugGpuVariant=0
                    repeat(80){renderer.onDrawFrame(null)};GLES20.glFinish()
                    repeat(8){round->
                        for(variant in if(round%2==0)listOf(0,1,2,3) else listOf(3,2,1,0)) {
                            val item=batch(name,variant,round);runs.put(item)
                        }
                    }
                }
                if(supported)GLES30.glDeleteQueries(1,query,0)
                report.put("benchmarks",runs)
            }
            val required=arguments.getString("requireVariant")?.toIntOrNull()
            if(required!=null)check(equivalent[required]){"Required variant $required changed the appearance"}
            report.put("passed",true)
            File(targetContext.filesDir,"glass-gpu-check.json").writeText(report.toString(2))
            finish(0,Bundle().apply{putString("report",report.toString())})
        }catch(e:Throwable){
            report.put("passed",false).put("pixel_cases",quality).put("benchmarks",runs).put("error",e.stackTraceToString())
            finish(1,Bundle().apply{putString("report",report.toString())})
        }finally{
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
            if(surface!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,surface)
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context)
            EGL14.eglTerminate(display)
        }
    }
}
