package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import com.carter.glasslauncher.ui.MusicPlaybackObserver
import org.json.JSONArray
import org.json.JSONObject

/** Real local MediaSession callbacks, without changing the user's Spotify playback. */
class MusicObserverCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject()
        val observer = MusicPlaybackObserver(targetContext)
        val session = MediaSession(targetContext, "Launcher observer regression check")
        var current: MusicPlaybackObserver.Playing? = null
        var notifications = 0
        var toggles = 0
        val adopt = MusicPlaybackObserver::class.java.getDeclaredMethod("adopt", List::class.java).apply { isAccessible = true }
        val publish = MusicPlaybackObserver::class.java.getDeclaredMethod("publish").apply { isAccessible = true }
        fun main(block: () -> Unit) = runOnMainSync(block)
        fun waitFor(message: String, predicate: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 4_000L
            while (SystemClock.elapsedRealtime() < end) {
                var ready = false
                main { ready = predicate() }
                if (ready) return
                Thread.sleep(25)
            }
            error(message)
        }
        fun state(value: Int) = PlaybackState.Builder().setState(value, 0L, 1f)
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT).build()
        fun metadata(title: String, art: Bitmap?) = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Launcher test")
            .apply { if (art != null) putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art) }.build()
        val art = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        try {
            main {
                session.setCallback(object : MediaSession.Callback() { override fun onPause() { toggles++ } })
                session.setMetadata(metadata("Track one", art))
                session.setPlaybackState(state(PlaybackState.STATE_PLAYING))
                @Suppress("UNCHECKED_CAST")
                val packages = MusicPlaybackObserver::class.java.getDeclaredField("audioPackages").apply { isAccessible = true }
                    .get(observer) as MutableMap<String, Boolean>
                packages[targetContext.packageName] = true
                observer.start { current = it; notifications++ }
                adopt.invoke(observer, listOf(MediaController(targetContext, session.sessionToken)))
            }
            waitFor("Initial session missing") { current?.title == "Track one" && current?.isPlaying == true }
            val timings = JSONArray()
            repeat(5) {
                var elapsed = 0L
                main {
                    val start = System.nanoTime()
                    repeat(100) { publish.invoke(observer) }
                    elapsed = System.nanoTime() - start
                }
                timings.put(elapsed / 1_000_000.0)
            }
            report.put("publish_100_ms", timings)
            var firstArt: Bitmap? = null
            main { firstArt = current?.artwork }
            session.setPlaybackState(state(PlaybackState.STATE_PAUSED))
            waitFor("Pause callback lost") { current?.isPlaying == false && current?.artwork === firstArt }
            session.setMetadata(metadata("Track one", art.copy(Bitmap.Config.ARGB_8888, false)))
            Thread.sleep(200)
            main { check(current?.artwork === firstArt) { "Identical artwork was rebound" } }
            session.setPlaybackState(state(PlaybackState.STATE_PLAYING))
            waitFor("Resume callback lost") { current?.isPlaying == true }
            session.setPlaybackState(state(PlaybackState.STATE_BUFFERING))
            waitFor("Buffering lost playing state") { current?.isPlaying == true }
            session.setMetadata(metadata("Track two", null))
            waitFor("Old art leaked to new track") { current?.title == "Track two" && current?.artwork == null }
            val corrected = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            session.setMetadata(metadata("Track two", corrected))
            waitFor("Late cover was ignored") { current?.artwork?.getPixel(0, 0) == Color.RED }
            session.setMetadata(null)
            waitFor("Null metadata retained stale title") { current?.title == "" && current?.artwork == null }
            main { check(observer.transport("toggle")) }
            waitFor("Explicit transport command not delivered") { toggles == 1 }
            session.release()
            waitFor("Destroyed session was not cleared") { current?.packageName != targetContext.packageName }
            main { observer.stop() }
            val afterStop = notifications
            Thread.sleep(1200)
            main { check(notifications == afterStop) { "Callback survived observer stop" } }
            report.put("passed", true).put("pause_resume_buffering", true).put("identical_art_reused", true)
                .put("late_art_replaced", true).put("null_metadata_cleared", true)
                .put("explicit_transport", true).put("destroyed_session_cleared", true).put("stop_cleans_callbacks", true)
        } catch (error: Throwable) {
            report.put("passed", false).put("error", error.stackTraceToString())
        } finally {
            main { observer.stop(); session.release() }
        }
        finish(if (report.optBoolean("passed")) 0 else 1, Bundle().apply { putString("report", report.toString()) })
    }
}
