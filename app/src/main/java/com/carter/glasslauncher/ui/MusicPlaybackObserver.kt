package com.carter.glasslauncher.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import com.carter.glasslauncher.service.MediaWatchNotificationListenerService

/** Observes music sessions and sends explicit user transport commands while home is visible. */
class MusicPlaybackObserver(context: Context) {
    data class Playing(val packageName: String, val title: String, val artist: String, val artwork: android.graphics.Bitmap?,
        val isPlaying: Boolean, val actions: Long)
    private val app = context.applicationContext
    private val manager = app.getSystemService(MediaSessionManager::class.java)
    private val component = ComponentName(app, MediaWatchNotificationListenerService::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val tracked = LinkedHashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private val audioPackages = mutableMapOf<String, Boolean>()
    /**
     * Last metadata each session sent. Reading controller.metadata re-fetches the whole
     * parcel, album art included, over IPC on every play/pause callback (30-40 ms on the
     * main thread, several times as music starts), and the fresh Bitmap made every update
     * look like a new song.
     */
    private val metadataCache = HashMap<MediaSession.Token, MediaMetadata?>()
    private var listener: ((Playing?) -> Unit)? = null
    private var current: Playing? = null
    private val clear = Runnable { current = null; listener?.invoke(null) }
    private val changed = MediaSessionManager.OnActiveSessionsChangedListener { sessions -> adopt(sessions.orEmpty()) }

    fun start(callback: (Playing?) -> Unit) {
        stop()
        listener = callback
        runCatching {
            manager.addOnActiveSessionsChangedListener(changed, component, handler)
            adopt(manager.getActiveSessions(component))
        }.onFailure { callback(null) }
    }

    private fun isMusic(packageName: String): Boolean = audioPackages.getOrPut(packageName) {
        packageName in MUSIC_APPS || runCatching {
            app.packageManager.getApplicationInfo(packageName, 0).category == ApplicationInfo.CATEGORY_AUDIO
        }.getOrDefault(false)
    }

    private fun adopt(sessions: List<MediaController>) {
        val tokens = sessions.map { it.sessionToken }.toSet()
        tracked.keys.filter { it !in tokens }.forEach { remove(it) }
        sessions.filter { isMusic(it.packageName) }.forEach { controller ->
            val token = controller.sessionToken
            if (token !in tracked) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
                    override fun onMetadataChanged(metadata: MediaMetadata?) { metadataCache[token] = metadata; publish() }
                    override fun onSessionDestroyed() { remove(token); publish() }
                }
                runCatching { controller.registerCallback(callback, handler) }.onSuccess {
                    tracked[token] = controller to callback
                    metadataCache[token] = controller.metadata
                }
            }
        }
        publish()
    }

    private fun publish() {
        val sessions = tracked.values.map { it.first }
        val controller = sessions.filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            .maxByOrNull { it.playbackState?.lastPositionUpdateTime ?: 0L }
            ?: sessions.filter { it.playbackState?.state in setOf(PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING) }
                .maxByOrNull { if (it.packageName == current?.packageName) Long.MAX_VALUE else it.playbackState?.lastPositionUpdateTime ?: 0L }
        if (controller != null) {
            handler.removeCallbacks(clear)
            val metadata = if (metadataCache.containsKey(controller.sessionToken)) metadataCache[controller.sessionToken]
                else controller.metadata
            val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
            val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            // The cached metadata hands back the same Bitmap on play/pause, so artwork only
            // changes when the app sends new metadata. Apps often send a new track's title
            // first and its artwork in a later update, so never pin artwork to the title.
            // Spotify also sends updates with no artwork mid-song; keep the cover through those.
            val artwork = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: current?.takeIf { it.packageName == controller.packageName && it.title == title }?.artwork
            if (artwork !== current?.artwork) android.util.Log.i("MusicPlayer",
                "Artwork for \"$title\": ${artwork?.let { "${it.width}x${it.height}@${System.identityHashCode(it)}" }}")
            val next = Playing(controller.packageName, title, artist, artwork,
                controller.playbackState?.state == PlaybackState.STATE_PLAYING ||
                    (controller.playbackState?.state == PlaybackState.STATE_BUFFERING && current?.isPlaying == true),
                controller.playbackState?.actions ?: 0L)
            if (next != current) { current = next; listener?.invoke(next) }
        } else {
            // Track changes can briefly report buffering. Avoid ejecting/returning on every song.
            handler.removeCallbacks(clear)
            if (current != null) handler.postDelayed(clear, 900L) else listener?.invoke(null)
        }
    }

    /** Only explicit button presses reach transportControls. Never auto-start a session. */
    fun transport(command: String): Boolean {
        val controller = tracked.values.map { it.first }.firstOrNull { it.packageName == current?.packageName }
            ?: return false
        val action = when (command) {
            "previous" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
            "next" -> PlaybackState.ACTION_SKIP_TO_NEXT
            else -> if (current?.isPlaying == true) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
        }
        val supported = controller.playbackState?.actions ?: 0L
        if (supported and action == 0L && !(command == "toggle" && supported and PlaybackState.ACTION_PLAY_PAUSE != 0L)) return false
        return runCatching {
            android.util.Log.i("MusicPlayer", "User transport: $command package=${controller.packageName} actions=$supported")
            when (command) {
                "previous" -> controller.transportControls.skipToPrevious()
                "next" -> controller.transportControls.skipToNext()
                else -> if (current?.isPlaying == true) controller.transportControls.pause() else controller.transportControls.play()
            }
        }.isSuccess
    }

    private fun remove(token: MediaSession.Token) {
        tracked.remove(token)?.let { (controller, callback) -> runCatching { controller.unregisterCallback(callback) } }
        metadataCache.remove(token)
    }

    fun stop() {
        handler.removeCallbacks(clear)
        runCatching { manager.removeOnActiveSessionsChangedListener(changed) }
        tracked.keys.toList().forEach(::remove)
        listener = null
        current = null
    }

    companion object {
        private val MUSIC_APPS = setOf("com.spotify.tv.android", "com.spotify.music",
            "com.amazon.bueller.music", "com.amazon.mp3", "com.apple.android.music",
            "com.deezer.android.tv", "com.pandora.android.atv", "com.tidal.tv")
    }
}
