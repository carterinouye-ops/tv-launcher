package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Bundle
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.*
import com.carter.glasslauncher.util.StackBlur
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Actual-driver checks for localized contrast, clear detail, and independent music emission. */
class ClearContrastCheck : Instrumentation() {
    override fun onCreate(args:Bundle?){super.onCreate(args);start()}
    override fun onStart(){
        val report=JSONObject();val cases=JSONArray()
        val display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var context=EGL14.EGL_NO_CONTEXT;var surface=EGL14.EGL_NO_SURFACE
        try {
            val optics=GlassOptics.table()
            check((0 until optics.capacity()).all{optics[it].isFinite() && optics[it] in 0f..1f})
            check(optics[0]*GlassOptics.DISPLACEMENT_SCALE>.9f){"Lens still collapses at its outer rim"}
            check(optics[(GlassOptics.SIZE-1)*4]==0f && optics[(GlassOptics.SIZE-1)*4+1]==1f)
                {"Lens does not meet its aligned flat face"}
            check((GlassOptics.SIZE-16 until GlassOptics.SIZE).all{optics[it*4]*GlassOptics.DISPLACEMENT_SCALE<.0001f})
                {"Lens has a hard step at its inner join"}
            report.put("optical_profile_finite_and_smooth",true)
            check(EGL14.eglInitialize(display,IntArray(2),0,IntArray(2),1))
            val configs=arrayOfNulls<android.opengl.EGLConfig>(1);val count=IntArray(1)
            check(EGL14.eglChooseConfig(display,intArrayOf(EGL14.EGL_RENDERABLE_TYPE,0x40,EGL14.EGL_SURFACE_TYPE,EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,EGL14.EGL_NONE),0,configs,0,1,count,0)&&count[0]>0)
            context=EGL14.eglCreateContext(display,configs[0],EGL14.EGL_NO_CONTEXT,intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,3,EGL14.EGL_NONE),0)
            surface=EGL14.eglCreatePbufferSurface(display,configs[0],intArrayOf(EGL14.EGL_WIDTH,1920,EGL14.EGL_HEIGHT,1080,EGL14.EGL_NONE),0)
            check(EGL14.eglMakeCurrent(display,surface,surface,context))
            val renderer=GlassRenderer().apply{windowWidth=1920;windowHeight=1080;displayDensity=2f}
            renderer.onSurfaceCreated(null,null);renderer.onSurfaceChanged(null,1920,1080)
            renderer.panels[0]=GlassPanel(730f,60f,1189f,124f,32f,dynamic=true)
            renderer.panels[2]=GlassPanel(112f,780f,1808f,1020f,targetContext.resources.getDimension(R.dimen.dock_corner),dynamic=true)
            val pixels=ByteBuffer.allocateDirect(1920*1080*4)
            fun render(disabled:Boolean):ByteArray {
                renderer.debugDisableAdaptiveContrast=disabled
                repeat(2){renderer.onDrawFrame(null)};GLES20.glFinish();pixels.clear()
                GLES20.glReadPixels(0,0,1920,1080,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,pixels)
                check(GLES20.glGetError()==GLES20.GL_NO_ERROR)
                return ByteArray(pixels.capacity()).also{pixels.rewind();pixels.get(it)}
            }
            fun channel(data:ByteArray,x:Int,y:Int,c:Int=0)=data[((1079-y)*1920+x)*4+c].toInt()and 255
            fun insideGlass(x:Int,y:Int)=(x in 726..1193 && y in 56..128)||(x in 108..1812 && y in 776..1024)
            val dir=targetContext.externalMediaDirs.first()
            fun save(data:ByteArray,name:String){
                val argb=IntArray(1920*1080)
                for(y in 0 until 1080)for(x in 0 until 1920)argb[y*1920+x]=(channel(data,x,y,3) shl 24)or(channel(data,x,y) shl 16)or(channel(data,x,y,1) shl 8)or channel(data,x,y,2)
                val b=Bitmap.createBitmap(argb,1920,1080,Bitmap.Config.ARGB_8888)
                File(dir,name).outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()
            }
            for(name in listOf("dark","mid","bright","detail","photo")) {
                val wall=if(name=="photo")BitmapFactory.decodeResource(targetContext.resources,R.drawable.wallpaper_lakeside,BitmapFactory.Options().apply{inSampleSize=2})
                else Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888).apply{
                    if(name=="detail"){
                        val row=IntArray(1920){x->if(x/16%2==0)0xffbbbbbb.toInt()else 0xfff2f2f2.toInt()}
                        for(y in 0 until 1080)setPixels(row,0,1920,0,y,1920,1)
                    }else eraseColor(when(name){"dark"->0xff202020.toInt();"mid"->0xff777777.toInt();else->0xffffffff.toInt()})
                }
                renderer.setWallpaper(wall,StackBlur.blurAndDarken(wall,8,3,5,0),false)
                val before=render(true);val after=render(false)
                var outsideChanges=0;var alphaChanges=0;var changed=0;var increases=0
                for(y in 0 until 1080)for(x in 0 until 1920){
                    if(channel(before,x,y,3)!=channel(after,x,y,3))alphaChanges++
                    for(c in 0..2){val b=channel(before,x,y,c);val a=channel(after,x,y,c)
                        if(a!=b){changed++;if(!insideGlass(x,y))outsideChanges++}
                        if(a>b+1)increases++
                    }
                }
                val item=JSONObject().put("case",name).put("outside_changes",outsideChanges).put("alpha_changes",alphaChanges).put("changed_channels",changed)
                check(outsideChanges==0 && alphaChanges==0){"Contrast changed wallpaper or coverage in $name"}
                check(increases==0){"Contrast brightened pixels in $name"}
                when(name){
                    "dark","mid"->check(changed==0){"Dark/mid content was dimmed"}
                    "bright"->{
                        val ratio=channel(after,960,92).toDouble()/channel(before,960,92)
                        item.put("bright_transmission_ratio",ratio)
                        // Near-white compression is partly offset by the pale neutral
                        // transmission; it must still provide a bounded correction.
                        check(ratio in .96.. .99){"Bright correction missing or excessive: $ratio"}
                    }
                    "detail"->{
                        var strongest=0;var retained=0
                        // Measure stripe contrast, not a one-pixel derivative: fine
                        // scatter softens transitions while preserving broad detail.
                        for(x in 770 until 1134){val b=kotlin.math.abs(channel(before,x,92)-channel(before,x+16,92))
                            if(b>strongest){strongest=b;retained=kotlin.math.abs(channel(after,x,92)-channel(after,x+16,92))}}
                        check(strongest>20 && retained>=strongest*.75){"Clear detail was blurred away: $strongest/$retained"}
                        item.put("edge_contrast_before",strongest).put("edge_contrast_after",retained)
                        // Isolate transmission from polished-edge lighting so the
                        // bright/dark reflection contour cannot mask a clear band.
                        renderer.debugDisableSurfaceLight=true
                        val transmission=render(false)
                        renderer.debugDisableSurfaceLight=false
                        val profile=(4..100).map { depth ->
                            (400 until 1500).maxOf { x ->
                                kotlin.math.abs(channel(transmission,x,780+depth)-channel(transmission,x+16,780+depth))
                            }
                        }
                        val maxStep=profile.zipWithNext { a,b -> kotlin.math.abs(a-b) }.maxOrNull() ?: 0
                        check(profile.take(60).maxOrNull()!!<=profile.last()*1.12)
                            {"Bent glass still switches to a clearer material: $profile"}
                        check(profile.take(60).minOrNull()!!>=profile.last()*.80)
                            {"Bent transmission erased the icy background detail: $profile"}
                        check(profile.last()>20){"Dock face lost recognizable background detail"}
                        check(maxStep<=3){"Dock finish has an abrupt interior break: $maxStep"}
                        item.put("dock_transmission_profile_without_surface_light_4_to_100px",JSONArray(profile))
                            .put("dock_bend_depth_px",240f*0.30f)
                            .put("dock_profile_max_step",maxStep).put("dock_bent_and_flat_finish_matched",true)
                    }
                    "photo"->{save(before,"adaptive-clear-before.png");save(after,"adaptive-clear-after.png")}
                }
                cases.put(item)
            }
            // The new surface light must change the curved edges, not replace the
            // clear centre, change coverage, or tint the wallpaper outside the glass.
            renderer.debugDisableSurfaceLight=true
            val originalSurface=render(false)
            renderer.debugDisableSurfaceLight=false
            val reflectedSurface=render(false)
            var edgeChanges=0
            for(y in 0 until 1080)for(x in 0 until 1920)for(c in 0..3) {
                if(channel(originalSurface,x,y,c)!=channel(reflectedSurface,x,y,c)) {
                    check(c!=3 && insideGlass(x,y)){"Surface light escaped the glass or changed coverage"}
                    edgeChanges++
                }
            }
            check(edgeChanges>1000){"Surface light did not reach the glass edges"}
            for((x,y) in listOf(960 to 92,960 to 900))for(c in 0..3)
                check(channel(originalSurface,x,y,c)==channel(reflectedSurface,x,y,c)){"Surface light changed the clear face"}
            save(originalSurface,"surface-light-before.png");save(reflectedSurface,"surface-light-after.png")
            report.put("surface_edge_changed_channels",edgeChanges).put("surface_clear_face_identical",true)
            renderer.musicPlayer=MusicPlayerFrame(progress=1f,left=730f,top=60f,right=1189f,bottom=124f,
                expandedLeft=730f,expandedTop=60f,expandedRight=1189f,expandedBottom=730f,waveBottom=316f)
            renderer.musicWave=MusicWaveFrame(amount=1f,energy=.65f,bass=.8f,highs=.5f,time=1.3f,
                color=0xffef5441.toInt(),secondary=0xff2dced0.toInt(),tertiary=0xffb36bf3.toInt())
            fun waveHash():String {
                fun field(n:String)=GlassRenderer::class.java.getDeclaredField(n).apply{isAccessible=true}.get(renderer) as IntArray
                val fbo=field("waveFramebuffers")[1];val w=field("waveTexWidths")[1];val h=field("waveTexHeights")[1];check(fbo!=0)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,fbo)
                val format=IntArray(1);val type=IntArray(1)
                GLES20.glGetIntegerv(GLES30.GL_IMPLEMENTATION_COLOR_READ_FORMAT,format,0);GLES20.glGetIntegerv(GLES30.GL_IMPLEMENTATION_COLOR_READ_TYPE,type,0)
                val bytesPerPixel=when(type[0]){GLES20.GL_UNSIGNED_BYTE->4;GLES20.GL_FLOAT->16;GLES30.GL_HALF_FLOAT->8;else->error("Unexpected read type ${type[0]}")}
                check(format[0]==GLES20.GL_RGBA)
                val data=ByteBuffer.allocateDirect(w*h*bytesPerPixel)
                GLES20.glReadPixels(0,0,w,h,format[0],type[0],data);check(GLES20.glGetError()==GLES20.GL_NO_ERROR)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,0)
                val bytes=ByteArray(data.capacity());data.rewind();data.get(bytes)
                return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
            }
            render(true);val originalWave=waveHash();render(false);val adaptedWave=waveHash()
            check(originalWave==adaptedWave){"Contrast changed music emission"}
            report.put("music_texture_identical",true).put("music_texture_sha256",originalWave).put("passed",true)
            // Recreate the uncovered scene in Apple's 12.6s slider close-up, then
            // render the production shader on the real GPU for visual comparison.
            // This is a known synthetic backdrop, not a screenshot fed back as glass.
            renderer.musicWave=MusicWaveFrame();renderer.musicPlayer=MusicPlayerFrame()
            for(i in renderer.panels.indices)renderer.panels[i]=GlassPanel()
            renderer.panels[0]=GlassPanel(1052.159f,438.109f,1326.183f,657.631f,109.664f,dynamic=true)
            val reference=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888)
            reference.eraseColor(0xffeeeeee.toInt())
            val canvas=Canvas(reference);val paint=Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color=0xffdadada.toInt();canvas.drawRoundRect(134f,529.5f,1775f,571.5f,21f,21f,paint)
            paint.color=0xff389bf6.toInt();canvas.drawRoundRect(134f,529.5f,1210.171f,571.5f,21f,21f,paint)
            renderer.setWallpaper(reference,StackBlur.blurAndDarken(reference,8,3,5,0),false)
            save(render(false),"apple-reference-gpu.png")
            report.put("reference_scene","12.6s Apple Newsroom slider, reconstructed backdrop and production shader")
            // Appearance is not fitted to this second moving frame.
            renderer.panels[0]=GlassPanel(848.381f,440.028f,1109.675f,656.028f,105.849f,dynamic=true)
            val holdout=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888)
            holdout.eraseColor(0xffeeeeee.toInt())
            val holdoutCanvas=Canvas(holdout)
            paint.color=0xffdadada.toInt();holdoutCanvas.drawRoundRect(164f,529.5f,1745f,571.5f,21f,21f,paint)
            paint.color=0xff389bf6.toInt();holdoutCanvas.drawRoundRect(164f,529.5f,982f,571.5f,21f,21f,paint)
            renderer.setWallpaper(holdout,StackBlur.blurAndDarken(holdout,8,3,5,0),false)
            save(render(false),"apple-holdout-gpu.png")
            // A pure frosted sidebar must ignore the sharp wallpaper entirely,
            // and its blurred stripes must remain aligned even beside its lip.
            val fixedBlur=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888)
            val row=IntArray(1920){x->if(x/16%2==0)0xff787878.toInt()else 0xffb4b4b4.toInt()}
            for(y in 0 until 1080)fixedBlur.setPixels(row,0,1920,0,y,1920,1)
            fun solid(color:Int)=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888).apply{eraseColor(color)}
            for(i in renderer.panels.indices)renderer.panels[i]=GlassPanel()
            renderer.browseFrame=BrowseGlassFrame(1f,112f,780f,1808f,1020f)
            renderer.setWallpaper(solid(0xff101010.toInt()),fixedBlur,false)
            val firstFrost=render(false)
            renderer.setWallpaper(solid(0xfff0f0f0.toInt()),fixedBlur,false)
            val secondFrost=render(false)
            for(y in 140..940 step 17)for(x in 90..386)for(c in 0..2)
                check(channel(firstFrost,x,y,c)==channel(secondFrost,x,y,c))
                    {"Services frost sampled the sharp wallpaper at $x,$y"}
            for(x in 90..120)for(c in 0..2)
                check(kotlin.math.abs(channel(secondFrost,x,200,c)-channel(secondFrost,x+128,200,c))<=1)
                    {"Services frost refracted its blurred backdrop at $x"}
            report.put("sidebar_ignores_sharp_wallpaper",true).put("sidebar_blur_alignment",true)
            save(secondFrost,"sidebar-frost-check.png")
        }catch(t:Throwable){report.put("passed",false).put("error",t.stackTraceToString())}
        finally{
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
            if(surface!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,surface)
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context)
            EGL14.eglTerminate(display)
        }
        report.put("cases",cases)
        File(targetContext.externalMediaDirs.first(),"clear-contrast-check.json").writeText(report.toString(2))
        finish(if(report.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",report.toString())})
    }
}
