package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LauncherReturnCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject(); val cases = JSONArray()
        try {
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(3000)
            fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
            fun active() = field("launcherActive") as Boolean
            val browser = field("streamingBrowser") as StreamingBrowserController
            val inputs = field("inputMorph") as InputMorphController
            val spotlight = field("spotlightController") as SpotlightController
            val player = field("musicPlayer") as MusicPlayerController
            val renderer = field("glassRenderer") as GlassRenderer
            val surface = activity.findViewById<GLSurfaceView>(R.id.gl_glass)
            val clock = activity.findViewById<View>(R.id.clock_card)
            fun waitFor(message: String, condition: () -> Boolean) {
                val end = SystemClock.elapsedRealtime() + 8000L
                while (SystemClock.elapsedRealtime() < end) {
                    var ready = false
                    runOnMainSync { ready = condition() }
                    if (ready) return
                    Thread.sleep(30)
                }
                error(message)
            }
            fun runCase(name: String, settleMs: Long, prepare: () -> Unit) {
                val result = JSONObject().put("name", name)
                runOnMainSync { prepare() }
                Thread.sleep(settleMs)
                targetContext.startActivity(Intent().setComponent(ComponentName("com.carter.glasslauncher.test",
                    "com.carter.glasslauncher.check.ReturnProbeActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                waitFor("Launcher never paused") { !active() }
                var pausedMorph = 0f
                runOnMainSync {
                    pausedMorph = field("cardMorphProgress") as Float
                    result.put("paused_card_morph", pausedMorph)
                    result.put("paused_player", player.isActive).put("paused_browser", browser.isActive)
                    result.put("paused_inputs", inputs.isOpen)
                }
                Thread.sleep(500)
                runOnMainSync { result.put("paused_card_morph_later", field("cardMorphProgress")) }
                val began = SystemClock.elapsedRealtime()
                targetContext.startActivity(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                waitFor("Launcher never resumed") { active() }
                result.put("resume_observed_ms", SystemClock.elapsedRealtime() - began)
                Thread.sleep(900)
                runOnMainSync {
                    check((field("cardMorphProgress") as Float) == 0f) { "Old widget morph survived return" }
                    check(!browser.isActive && !player.isActive && !inputs.isOpen) { "Old panel survived return" }
                    check(clock.alpha == 1f && clock.scaleX == 1f && clock.scaleY == 1f) { "Clock returned hidden or scaled" }
                    check(renderer.browseFrame == null && renderer.musicPlayer.progress == 0f && renderer.playerTween == null) { "Transient GL state survived return" }
                    check(activity.findViewById<View>(R.id.dock).translationY == 0f) { "Dock returned lifted" }
                    check(!spotlight.isExpanded) { "Widget remained expanded" }
                }
                val gl = CountDownLatch(1)
                surface.queueEvent { result.put("gl_error", GLES20.glGetError()); gl.countDown() }
                surface.requestRender()
                check(gl.await(4, TimeUnit.SECONDS)) { "GL surface failed to resume" }
                check(result.getInt("gl_error") == GLES20.GL_NO_ERROR) { "GL error after return" }
                val clean = pausedMorph == 0f && !result.getBoolean("paused_player") && !result.getBoolean("paused_browser") && !result.getBoolean("paused_inputs")
                result.put("clean_on_pause", clean)
                cases.put(result)
            }
            runCase("Resting Home", 100) { }
            runCase("Inputs opening", 160) { inputs.open() }
            runCase("Inputs settled", 1300) { inputs.open() }
            runCase("Widget opening", 180) {
                spotlight.showFromInputs(Spotlight(true, "Return check", null, null, null, null, null, null))
            }
            runCase("Entertainment opening", 180) { browser.open() }
            runCase("Entertainment settled", 1800) { browser.open() }
            runCase("Player opening", 200) {
                player.bind(MusicPlaybackObserver.Playing("com.spotify.tv.android", "Return check", "", null, true, 0L)); player.open()
            }
            repeat(3) { runCase("Rapid return $it", 50) { browser.open() } }
            var clean = true
            for (i in 0 until cases.length()) if (!cases.getJSONObject(i).getBoolean("clean_on_pause")) clean = false
            report.put("all_pauses_clean", clean).put("passed", clean)
        } catch (error: Throwable) { report.put("passed", false).put("error", error.stackTraceToString()) }
        report.put("cases", cases)
        finish(if (report.optBoolean("passed")) 0 else 1, Bundle().apply { putString("report", report.toString()) })
    }
}
