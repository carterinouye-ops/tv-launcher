package com.carter.glasslauncher.check

import android.Manifest
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import com.carter.glasslauncher.R
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.ui.MusicPlayerController
import com.carter.glasslauncher.ui.MusicPlaybackObserver
import com.carter.glasslauncher.ui.view.MusicWaveView
import com.carter.glasslauncher.ui.view.SegmentedNav
import org.json.JSONObject

/** Exercises the real permission flow and visualizer lifecycle, without transport commands. */
class MusicAccessCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject()
        var wave: MusicWaveView? = null
        val session = MediaSession(targetContext, "Launcher audio access check")
        try {
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(2000)
            val nav = activity.findViewById<SegmentedNav>(R.id.nav)
            wave = SegmentedNav::class.java.getDeclaredField("musicWaves").apply { isAccessible = true }.get(nav) as MusicWaveView
            val audio = MusicWaveView::class.java.getDeclaredField("lastAudio").apply { isAccessible = true }
            val visualizer = MusicWaveView::class.java.getDeclaredField("visualizer").apply { isAccessible = true }
            val running = MusicWaveView::class.java.getDeclaredField("running").apply { isAccessible = true }
            runOnMainSync {
                val observer = MainActivity::class.java.getDeclaredField("musicObserver").apply { isAccessible = true }
                    .get(activity) as MusicPlaybackObserver
                @Suppress("UNCHECKED_CAST")
                val packages = MusicPlaybackObserver::class.java.getDeclaredField("audioPackages").apply { isAccessible = true }
                    .get(observer) as MutableMap<String, Boolean>
                packages[targetContext.packageName] = true
                // A real session survives the permission dialog's pause/resume cycle.
                // Blank metadata keeps this test out of persisted watch history.
                session.setMetadata(MediaMetadata.Builder().build())
                session.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0L, 1f).build())
                session.isActive = true
            }
            val deadline = SystemClock.elapsedRealtime() + 45_000L
            var receiving = false
            while (SystemClock.elapsedRealtime() < deadline) {
                runOnMainSync { receiving = visualizer.get(wave) != null && audio.getLong(wave) > 0L }
                if (receiving) break
                Thread.sleep(100)
            }
            check(targetContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { "Audio access was not recovered" }
            runOnMainSync {
                report.put("wave_running", running.getBoolean(wave)).put("visualizer_attached", visualizer.get(wave) != null)
                    .put("last_audio_timestamp", audio.getLong(wave))
            }
            check(receiving) { "No live FFT callbacks after audio access" }
            report.put("permission_granted", true).put("fft_callbacks_received", true)
            runOnMainSync { wave.setSurfaceVisible(false) }
            Thread.sleep(300)
            runOnMainSync { check(visualizer.get(wave) == null && !running.getBoolean(wave)) { "Hidden wave retained capture" } }
            report.put("offscreen_capture_released", true)
            runOnMainSync { wave.setSurfaceVisible(true) }
            Thread.sleep(1400)
            runOnMainSync { check(visualizer.get(wave) != null && audio.getLong(wave) > 0L) { "Capture did not resume" } }
            report.put("visible_capture_reconnected", true)
            val player = MainActivity::class.java.getDeclaredField("musicPlayer").apply { isAccessible = true }
                .get(activity) as MusicPlayerController
            val progress = MusicPlayerController::class.java.getDeclaredField("progress").apply { isAccessible = true }
            fun waitForProgress(expected: Float) {
                val end = SystemClock.elapsedRealtime() + 6_000L
                while (SystemClock.elapsedRealtime() < end) {
                    var complete = false
                    runOnMainSync { complete = progress.getFloat(player) == expected }
                    if (complete) return
                    Thread.sleep(50)
                }
                error("Player transition did not reach $expected")
            }
            runOnMainSync { player.open() }
            waitForProgress(1f)
            runOnMainSync { check(player.isActive); player.close() }
            waitForProgress(0f)
            report.put("player_open_close", true).put("passed", true)
        } catch (error: Throwable) {
            report.put("passed", false).put("error", error.stackTraceToString())
        } finally {
            runOnMainSync { wave?.setSurfaceVisible(false); session.release() }
        }
        finish(if (report.optBoolean("passed")) 0 else 1, Bundle().apply { putString("report", report.toString()) })
    }
}
