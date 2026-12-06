package com.carter.glasslauncher.check
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.View
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.ui.MusicPlayerController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.json.JSONArray

class PlayerOpenCheck:Instrumentation(){
 override fun onCreate(args:Bundle?){super.onCreate(args);start()}
 override fun onStart(){
  val report=JSONObject();val samples=JSONArray()
  try{
   val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
   Thread.sleep(4000)
   fun field(n:String)=MainActivity::class.java.getDeclaredField(n).apply{isAccessible=true}.get(a)!!
   val player=field("musicPlayer") as MusicPlayerController
   val renderer=field("glassRenderer") as GlassRenderer
   val surface=a.findViewById<GLSurfaceView>(R.id.gl_glass)
   fun pf(n:String)=MusicPlayerController::class.java.getDeclaredField(n).apply{isAccessible=true}.get(player)
   val drawing=GlassRenderer::class.java.getDeclaredField("drawingPlayer").apply{isAccessible=true}
   val controls=GlassRenderer::class.java.getDeclaredField("playerControlProgram").apply{isAccessible=true}
   report.put("current",pf("current").toString()).put("controlsProgram",controls.get(renderer).toString())
   runOnMainSync{player.close()};Thread.sleep(1400)
   for(cycle in 0..2){
    runOnMainSync{player.open()}
    val began=System.nanoTime()
    repeat(90){index->
     val s=JSONObject().put("cycle",cycle).put("ms",(System.nanoTime()-began)/1000000)
     s.put("uiProgress",pf("progress")).put("active",player.isActive)
     if(index==13){
      a.runOnUiThread{Thread.sleep(180)}
     }
     val latch=CountDownLatch(1)
     surface.queueEvent{
      val d=drawing.get(renderer) as com.carter.glasslauncher.gl.MusicPlayerFrame
      s.put("glProgress",d.progress).put("publishedProgress",renderer.musicPlayer.progress).put("tween",renderer.playerTween?.progressAt(System.nanoTime()))
      s.put("bounds",JSONArray(listOf(renderer.panels[0].left,renderer.panels[0].top,renderer.panels[0].right,renderer.panels[0].bottom)))
      s.put("glError",GLES20.glGetError()).put("controlBytes",renderer.debugPlayerControlBytes())
      latch.countDown()
     }
     check(latch.await(3,TimeUnit.SECONDS)){"GL thread stalled"};samples.put(s)
     Thread.sleep(16)
    }
    check(player.isActive && (pf("progress") as Float)==1f){"Cycle $cycle did not finish: active=${player.isActive}, progress=${pf("progress")}, title=${pf("current")}"}
    runOnMainSync{player.close()};Thread.sleep(1200)
   }
   var maxLead=0.0
   for(i in 0 until samples.length()){
    val sample=samples.getJSONObject(i)
    maxLead=maxOf(maxLead,sample.getDouble("glProgress")-sample.getDouble("publishedProgress"))
    check(sample.getInt("glError")==GLES20.GL_NO_ERROR){"Graphics error"}
   }
   check(maxLead<.04){"Glass advanced ahead of native content: $maxLead"}
   // Cancel immediately after open's posted preparation starts its zero animator frame.
   val root=a.findViewById<View>(R.id.root)
   val closed=CountDownLatch(1)
   runOnMainSync{player.open();root.post{player.close();closed.countDown()}}
   check(closed.await(4,TimeUnit.SECONDS));Thread.sleep(1250)
   check(!player.isActive && (pf("progress") as Float)==0f){"Cancelled opening revived"}
   check(renderer.musicPlayer.progress==0f && renderer.playerTween==null){"Cancelled opening left ghost glass"}
   // Reversing the opening repeatedly must also finish with no player or tween.
   repeat(4){
    runOnMainSync{player.open()};Thread.sleep(180)
    runOnMainSync{player.close()};Thread.sleep(1200)
    check(renderer.musicPlayer.progress==0f && renderer.playerTween==null){"Interrupted opening left glass"}
   }
   report.put("max_gl_lead",maxLead).put("zero_frame_cancel_passed",true).put("interrupted_openings",4)
   report.put("passed",true)
  }catch(e:Throwable){report.put("passed",false).put("error",e.stackTraceToString())}
  report.put("samples",samples)
  finish(if(report.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",report.toString())})
 }
}
