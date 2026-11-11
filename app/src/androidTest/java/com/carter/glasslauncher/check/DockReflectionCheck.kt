package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import com.carter.glasslauncher.ui.view.DockReflectionView
import com.carter.glasslauncher.R
import java.io.File
import org.json.JSONObject

/** Focus illumination remains clipped, translucent, interruptible, and idle after settling. */
class DockReflectionCheck : Instrumentation() {
    override fun onCreate(args: Bundle?) { super.onCreate(args); start() }
    override fun onStart() {
        val report=JSONObject()
        try {
            lateinit var view: DockReflectionView
            val bitmap=Bitmap.createBitmap(1696,240,Bitmap.Config.ARGB_8888)
            val data=IntArray(1696*240)
            val corner=targetContext.resources.getDimension(R.dimen.dock_corner)
            fun pixels():IntArray {
                runOnMainSync { bitmap.eraseColor(Color.TRANSPARENT);view.draw(Canvas(bitmap)) }
                bitmap.getPixels(data,0,1696,0,0,1696,240)
                return data
            }
            runOnMainSync { view=DockReflectionView(targetContext);view.layout(0,0,1696,240) }
            check(pixels().all{it==0})
            fun checkLight(x:Float,color:Int) {
                runOnMainSync { view.setTarget(x,color,true,false) }
                val frame=pixels()
                check(Color.alpha(frame[6*1696+x.toInt()]) in 1..60)
                var visible=0
                for(y in 0 until 240)for(px in 0 until 1696) {
                    val alpha=Color.alpha(frame[y*1696+px])
                    if(alpha>0)visible++
                    check(alpha<=60){"Focus reflection became opaque"}
                    if(y in 40..199)check(alpha==0){"Focus reflection entered the clear face"}
                    val dx=maxOf(corner-px,px-(1696f-corner),0f)
                    val dy=maxOf(corner-y,y-(240f-corner),0f)
                    if(dx>0f && dy>0f && dx*dx+dy*dy>(corner+2f)*(corner+2f))
                        check(alpha==0){"Reflection escaped the rounded corner"}
                }
                check(visible>1000)
                val far=if(x<848)1500 else 200
                check(Color.alpha(frame[6*1696+far])==0){"Focus reflection flooded the whole dock"}
            }
            checkLight(80f,Color.RED);checkLight(1500f,Color.BLUE)
            runOnMainSync { view.setTarget(500f,Color.GREEN,true);view.setTarget(900f,Color.RED,true) }
            Thread.sleep(400)
            runOnMainSync {
                val f=DockReflectionView::class.java.getDeclaredField("animator").apply{isAccessible=true}
                check((f.get(view) as ValueAnimator?)?.isRunning!=true){"Focus light kept scheduling idle frames"}
                view.clear()
            }
            check(pixels().all{it==0}){"Paused focus light did not clear"}
            bitmap.recycle()
            report.put("passed",true).put("clipping",true).put("clear_face",true)
                .put("localized",true).put("interrupted_and_settled",true).put("cleared",true)
        }catch(t:Throwable){report.put("passed",false).put("error",t.stackTraceToString())}
        File(targetContext.externalMediaDirs.first(),"dock-reflection-check.json").writeText(report.toString(2))
        finish(if(report.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",report.toString())})
    }
}
