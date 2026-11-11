package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.carter.glasslauncher.gl.MusicPath
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.ui.MusicIslandController
import com.carter.glasslauncher.ui.MusicPlaybackObserver
import com.carter.glasslauncher.ui.StreamingBrowserController
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil

/** Regression checks for full focus visibility and a continuous connected music departure. */
class GlassPolishUiCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments);start() }
    private fun screenshot(name:String) {
        uiAutomation.takeScreenshot()?.let { b ->
            File(targetContext.filesDir,name).outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) };b.recycle()
        }
    }
    override fun onStart() {
        val report=JSONObject();val focus=JSONArray()
        try {
            val path=MusicPath(806f,68f,27f,1189f,92f,1776f,32f)
            var previous=Float.NEGATIVE_INFINITY;var returning=Float.POSITIVE_INFINITY;var joined=0
            for(i in 0..2000) {
                val p=i/2000f;val f=path.frame(p);val r=path.frame(1f-p,true)
                // Once free, the bead may settle back from its small release overshoot (a few px).
                check(f.x.isFinite() && f.rx>0f && f.ry>0f && (f.x+0.02f>=previous || (f.free && f.x>1776f-1f))){"Outward path reverses at $p"}
                check(r.x-0.02f<=returning || (r.free && r.x>1776f-1f)){"Return path reverses at $p"}
                previous=f.x;returning=r.x
                if(f.connected && 2f*maxOf(0f,f.x-f.rx-1189f)<f.join)joined++
            }
            val release=MusicPath.INNER+MusicPath.NECK
            // Inspect atPhase through frame's public timeline by finding the release crossing.
            var lo=0f;var hi=1f
            repeat(24){val m=(lo+hi)*.5f;if(path.frame(m).phase<release)lo=m else hi=m}
            val before=path.frame(lo-.00001f);val after=path.frame(hi+.00001f)
            check(abs(after.rx-before.rx)<.1f && abs(after.ry-before.ry)<.1f){"Release size jumps"}
            report.put("connected_ms",joined/2001.0*MusicPath.OUTWARD_DURATION_MS)
                .put("release_width_jump_px",abs(after.rx-before.rx)).put("motion_path_passed",true)
            check(joined/2001.0*MusicPath.OUTWARD_DURATION_MS>200){"Neck disconnects too early"}
            val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(4500)
            fun field(name:String):Any=MainActivity::class.java.getDeclaredField(name).apply{isAccessible=true}.get(a)!!
            val browser=field("streamingBrowser") as StreamingBrowserController
            val content=StreamingBrowserController::class.java.getDeclaredField("content").apply{isAccessible=true}.get(browser) as RecyclerView
            screenshot("polish-home.png")
            runOnMainSync{browser.open()};Thread.sleep(1600)
            screenshot("polish-entertainment.png")
            val sectionCount=content.adapter!!.itemCount
            for(section in 1 until sectionCount) {
                runOnMainSync{(content.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(section,0)}
                Thread.sleep(220)
                var row:RecyclerView?=null
                runOnMainSync{
                    fun find(v:View):RecyclerView? {
                        if(v is RecyclerView)return v
                        if(v is ViewGroup)for(i in 0 until v.childCount)find(v.getChildAt(i))?.let{return it}
                        return null
                    }
                    row=content.findViewHolderForAdapterPosition(section)?.itemView?.let(::find)
                }
                val list=row ?: continue
                val count=list.adapter?.itemCount ?: 0
                if(count==0 || list.adapter!!.getItemViewType(0)==2)continue
                for(position in listOf(0,minOf(1,count-1),count-1).distinct()) {
                    runOnMainSync{list.scrollToPosition(position)};Thread.sleep(180)
                    var tile:View?=null
                    runOnMainSync{tile=list.findViewHolderForAdapterPosition(position)?.itemView;tile?.requestFocus()}
                    Thread.sleep(220)
                    runOnMainSync{
                        val v=checkNotNull(tile){"Tile not laid out"};val rect=Rect();check(v.getGlobalVisibleRect(rect))
                        val expectedW=ceil(v.width*v.scaleX).toInt();val expectedH=ceil(v.height*v.scaleY).toInt()
                        val item=JSONObject().put("section",section).put("position",position).put("scale",v.scaleX)
                            .put("pivot_x",v.pivotX).put("pivot_y",v.pivotY).put("visible_width",rect.width())
                            .put("visible_height",rect.height()).put("expected_width",expectedW).put("expected_height",expectedH)
                        val viewport=list.parent as View
                        check(viewport.isHorizontalFadingEdgeEnabled) { "Row edge fade missing" }
                        check(v.rotationY==0f && v.rotationX==0f) { "Ordinary row artwork was bent" }
                        fun strength(left:Boolean)=viewport.javaClass.getDeclaredMethod(
                            if(left)"getLeftFadingEdgeStrength" else "getRightFadingEdgeStrength"
                        ).apply{isAccessible=true}.invoke(viewport) as Float
                        item.put("left_fade_strength",strength(true)).put("right_fade_strength",strength(false))
                        if(position==0)check(strength(true)==0f){"First title faded"}
                        if(position==count-1)check(strength(false)==0f){"Last title faded"}
                        focus.put(item)
                        check(abs(v.pivotX-v.width*.5f)<1 && abs(v.pivotY-v.height*.5f)<1){"Focus is not centered"}
                        check(v.scaleX>1.07f){"Title did not enlarge"}
                        check(rect.width()>=expectedW-2 && rect.height()>=expectedH-2){"Focus clipped: $item"}
                    }
                    if(section==1 && position<=1)screenshot("polish-title-$position.png")
                }
                if(count>8) {
                    val viewport=list.parent as View
                    runOnMainSync {
                        val tileWidth=list.getChildAt(0).width
                        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(count/2,(list.width-tileWidth)/2)
                    }
                    Thread.sleep(250)
                    val appearance=mutableListOf<Triple<ViewGroup,android.graphics.drawable.Drawable?,List<Int>>>()
                    runOnMainSync {
                        list.findViewHolderForAdapterPosition(count/2)!!.itemView.requestFocus()
                        for(i in 0 until list.childCount) {
                            val tile=list.getChildAt(i) as ViewGroup
                            appearance.add(Triple(tile,tile.background,(0 until tile.childCount).map{tile.getChildAt(it).visibility}))
                            tile.setBackgroundColor(android.graphics.Color.WHITE)
                            for(j in 0 until tile.childCount)tile.getChildAt(j).visibility=View.INVISIBLE
                        }
                    }
                    Thread.sleep(300)
                    fun capture():Bitmap {
                        Thread.sleep(140)
                        val raw=checkNotNull(uiAutomation.takeScreenshot())
                        return checkNotNull(raw.copy(Bitmap.Config.ARGB_8888,false)).also{raw.recycle()}
                    }
                    val length=viewport.horizontalFadingEdgeLength
                    val faded=capture()
                    runOnMainSync{viewport.isHorizontalFadingEdgeEnabled=false;viewport.invalidate()}
                    val solid=capture()
                    runOnMainSync{list.visibility=View.INVISIBLE}
                    val background=capture()
                    val origin=IntArray(2);runOnMainSync{viewport.getLocationOnScreen(origin)}
                    val y=origin[1]+viewport.height/2
                    fun opacity(x:Int):Double {
                        val f=faded.getPixel(origin[0]+x,y);val s=solid.getPixel(origin[0]+x,y);val b=background.getPixel(origin[0]+x,y)
                        var top=0.0;var bottom=0.0
                        for(shift in listOf(16,8,0)) {
                            val base=(b ushr shift)and 255;val delta=((s ushr shift)and 255)-base
                            top+=(((f ushr shift)and 255)-base)*delta.toDouble();bottom+=delta.toDouble()*delta
                        }
                        check(bottom>200){"Row fade sample has no artwork"};return top/bottom
                    }
                    val samples=JSONObject()
                    for(left in listOf(true,false)) {
                        val values=listOf(.15f,.5f,.85f).map { fraction ->
                            val inset=(length*fraction).toInt()
                            opacity(if(left)inset else viewport.width-1-inset)
                        }
                        check(values[0]<.3 && values[2]>.7 && values[0]<values[1] && values[1]<values[2]){"Row fade failed: $values"}
                        samples.put(if(left)"left_outer_to_inner" else "right_outer_to_inner",JSONArray(values))
                    }
                    val centerX=origin[0]+viewport.width/2
                    val centerChange=listOf(16,8,0).maxOf { shift ->
                        abs(((faded.getPixel(centerX,y) ushr shift)and 255)-((solid.getPixel(centerX,y) ushr shift)and 255))
                    }
                    check(centerChange<=1){"Focused row artwork was faded"}
                    report.put("row_edge_pixels",samples.put("focused_center_change",centerChange))
                    faded.recycle();solid.recycle();background.recycle()
                    runOnMainSync{
                        for((tile,background,visibility) in appearance) {
                            tile.background=background
                            visibility.forEachIndexed{i,value->tile.getChildAt(i).visibility=value}
                        }
                        list.visibility=View.VISIBLE;viewport.isHorizontalFadingEdgeEnabled=true
                    }
                    for(name in listOf("faded.png","solid.png","background.png","layout.txt"))
                        File(targetContext.getExternalFilesDir(null),"row-$name").delete()
                }
            }
            runOnMainSync{browser.close()};Thread.sleep(900)
            val island=field("musicIsland") as MusicIslandController
            val state=MusicIslandController::class.java.getDeclaredField("playing").apply{isAccessible=true}.get(island) as? MusicPlaybackObserver.Playing
            report.put("music_present",state!=null)
            if(state!=null) {
                runOnMainSync{island.onMusicChanged(null)};Thread.sleep(2400)
                runOnMainSync{island.onMusicChanged(state)}
                Thread.sleep(120)
                val animator=MusicIslandController::class.java.getDeclaredField("animator").apply{isAccessible=true}
                val progress=MusicIslandController::class.java.getDeclaredField("progress").apply{isAccessible=true}
                val render=MusicIslandController::class.java.getDeclaredMethod("render").apply{isAccessible=true}
                val renderer=field("glassRenderer") as com.carter.glasslauncher.gl.GlassRenderer
                runOnMainSync{(animator.get(island) as? android.animation.ValueAnimator)?.cancel();renderer.musicFlight=null}
                // Hold actual production poses so screenshot latency cannot skip the neck.
                for(p in listOf(.38f,.44f,.50f,.56f,.62f,1f)) {
                    runOnMainSync{progress.setFloat(island,p);render.invoke(island)}
                    Thread.sleep(150);screenshot("polish-music-${(p*100).toInt()}.png")
                }
                screenshot("polish-home.png")
            }
            report.put("focus",focus).put("passed",true)
            File(targetContext.filesDir,"glass-polish-check.json").writeText(report.toString(2))
            finish(0,Bundle().apply{putString("result",report.toString())})
        }catch(e:Throwable){
            report.put("focus",focus).put("passed",false).put("error",e.stackTraceToString())
            File(targetContext.filesDir,"glass-polish-check.json").writeText(report.toString(2))
            finish(1,Bundle().apply{putString("error",e.stackTraceToString())})
        }
    }
}
