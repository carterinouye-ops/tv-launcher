package com.carter.glasslauncher.check
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import com.carter.glasslauncher.gl.*
import com.carter.glasslauncher.ui.*
import java.io.FileInputStream
class PlayerGlassIsolation:Instrumentation(){
 override fun onCreate(args:Bundle?){super.onCreate(args);start()}
 override fun onStart(){try{
  val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
  Thread.sleep(4000)
  fun field(n:String)=MainActivity::class.java.getDeclaredField(n).apply{isAccessible=true}.get(a)!!
  val player=field("musicPlayer") as MusicPlayerController
  val renderer=field("glassRenderer") as GlassRenderer
  runOnMainSync{player.open()};Thread.sleep(1600)
  val geometry=MusicPlayerController::class.java.getDeclaredField("geometry").apply{isAccessible=true}
  val apply=MusicPlayerController::class.java.getDeclaredMethod("apply",Float::class.javaPrimitiveType).apply{isAccessible=true}
  val normal=geometry.get(player) as MusicPlayerFrame
  val wave=GlassRenderer::class.java.getDeclaredField("waveProgram").apply{isAccessible=true}
  val normalWave=wave.get(renderer)
  val record=uiAutomation.executeShellCommand("screenrecord --size 1920x1080 --bit-rate 32M --time-limit 19 /sdcard/player-isolation.mp4")
  Thread.sleep(6000)
  runOnMainSync{geometry.set(player,normal.copy(controlRects=null));apply.invoke(player,1f)}
  Thread.sleep(5500)
  val surface=a.findViewById<android.opengl.GLSurfaceView>(com.carter.glasslauncher.R.id.gl_glass)
  val changed=java.util.concurrent.CountDownLatch(1)
  surface.queueEvent{wave.set(renderer,null);changed.countDown()};changed.await()
  surface.requestRender();Thread.sleep(5500)
  val restored=java.util.concurrent.CountDownLatch(1)
  surface.queueEvent{wave.set(renderer,normalWave);restored.countDown()};restored.await()
  runOnMainSync{geometry.set(player,normal);apply.invoke(player,1f)}
  Thread.sleep(2500);record.close()
  finish(0,Bundle().apply{putString("result","baseline 0-6s; controls removed 6-11.5s; uncached wave 11.5-17s")})
 }catch(e:Throwable){finish(1,Bundle().apply{putString("error",e.stackTraceToString())})}}
}
