package com.carter.glasslauncher.ui

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.ContentObserver
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.carter.glasslauncher.service.MediaWatchNotificationListenerService

/** Observes music sessions and sends explicit user transport commands while home is visible. */
class MusicPlaybackObserver(context: Context) {
    data class Playing(val packageName: String, val title: String, val artist: String, val artwork: android.graphics.Bitmap?,
        val isPlaying: Boolean, val actions: Long)
    private val app = context.applicationContext
    private val manager = app.getSystemService(MediaSessionManager::class.java)
    private val component = ComponentName(app, MediaWatchNotificationListenerService::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private class Session(val controller: MediaController, val callback: MediaController.Callback,
        var state: PlaybackState?, var metadata: MediaMetadata?) {
        // Fed by onAudioInfoChanged; read once on adoption.
        var contentType = android.media.AudioAttributes.CONTENT_TYPE_UNKNOWN
        var resolvedMetadata: MediaMetadata? = null
        var resolvedArtwork: android.graphics.Bitmap? = null
        var artworkResolved = false
    }
    private val tracked = LinkedHashMap<MediaSession.Token, Session>()
    private val packageKinds = mutableMapOf<String, Kind>()
    private enum class Kind { MUSIC, VIDEO, UNKNOWN }
    private var listener: ((Playing?) -> Unit)? = null
    private var current: Playing? = null
    private var currentToken: MediaSession.Token? = null
    private var registered = false
    private var retryDelay = 1_000L
    private var clearScheduled = false
    private val clear = Runnable { clearScheduled = false; current = null; currentToken = null; listener?.invoke(null) }
    private val changed = MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
        if (listener != null) adopt(sessions.orEmpty())
    }
    private val retry = Runnable { subscribe() }
    private val accessChanged = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            if (listener != null) {
                detachSessionListener()
                subscribe()
            }
        }
    }

    fun start(callback: (Playing?) -> Unit) {
        stop()
        listener = callback
        runCatching { app.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("enabled_notification_listeners"), false, accessChanged) }
        subscribe()
    }

    /** A grant can return after start() failed; recover without leaving/reopening Home. */
    private fun subscribe() {
        if (listener == null) return
        handler.removeCallbacks(retry)
        runCatching {
            if (!registered) {
                manager.addOnActiveSessionsChangedListener(changed, component, handler)
                registered = true
            }
            adopt(manager.getActiveSessions(component))
            retryDelay = 1_000L
        }.onFailure {
            detachSessionListener()
            tracked.keys.toList().forEach(::remove)
            publish()
            handler.postDelayed(retry, retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(15_000L)
        }
    }

    private fun detachSessionListener() {
        if (registered) runCatching { manager.removeOnActiveSessionsChangedListener(changed) }
        registered = false
    }

    /**
     * Any music provider works: known apps and apps filed as audio always count, video
     * services never do, and every other app counts while its session looks like music.
     */
    private fun kind(packageName: String): Kind = packageKinds.getOrPut(packageName) {
        when {
            packageName in MUSIC_APPS -> Kind.MUSIC
            packageName == app.packageName || packageName in VIDEO_APPS ||
                packageName in com.carter.glasslauncher.data.StreamingServices.packages -> Kind.VIDEO
            else -> when (runCatching { app.packageManager.getApplicationInfo(packageName, 0).category }.getOrNull()) {
                ApplicationInfo.CATEGORY_AUDIO -> Kind.MUSIC
                ApplicationInfo.CATEGORY_VIDEO, ApplicationInfo.CATEGORY_IMAGE,
                ApplicationInfo.CATEGORY_GAME -> Kind.VIDEO
                else -> Kind.UNKNOWN
            }
        }
    }

    /** For apps without a known kind: music audio, or track metadata on a non-movie stream. */
    private fun isMusic(session: Session): Boolean {
        when (kind(session.controller.packageName)) {
            Kind.MUSIC -> return true
            Kind.VIDEO -> return false
            Kind.UNKNOWN -> Unit
        }
        val type = session.contentType
        if (type == android.media.AudioAttributes.CONTENT_TYPE_MUSIC) return true
        if (type == android.media.AudioAttributes.CONTENT_TYPE_MOVIE) return false
        val metadata = session.metadata ?: return false
        fun has(key: String) = !metadata.getString(key).isNullOrBlank()
        return has(MediaMetadata.METADATA_KEY_ARTIST) || has(MediaMetadata.METADATA_KEY_ALBUM) ||
            has(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
    }

    private fun adopt(sessions: List<MediaController>) {
        val tokens = sessions.map { it.sessionToken }.toSet()
        tracked.keys.filter { it !in tokens }.forEach(::remove)
        sessions.filter { kind(it.packageName) != Kind.VIDEO }.forEach { controller ->
            val token = controller.sessionToken
            if (token !in tracked) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        tracked[token]?.takeIf { it.controller === controller }?.state = state
                        publish()
                    }
                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        tracked[token]?.takeIf { it.controller === controller }?.metadata = metadata
                        publish()
                    }
                    override fun onAudioInfoChanged(info: MediaController.PlaybackInfo?) {
                        val session = tracked[token]?.takeIf { it.controller === controller } ?: return
                        session.contentType = info?.audioAttributes?.contentType
                            ?: android.media.AudioAttributes.CONTENT_TYPE_UNKNOWN
                        publish()
                    }
                    override fun onSessionDestroyed() {
                        if (tracked[token]?.controller === controller) { remove(token); publish() }
                    }
                }
                runCatching {
                    controller.registerCallback(callback, handler)
                    // Binder reads occur once on adoption. Every later update uses the
                    // exact snapshot delivered by the callback, including explicit nulls.
                    tracked[token] = Session(controller, callback, controller.playbackState, controller.metadata).apply {
                        contentType = controller.playbackInfo?.audioAttributes?.contentType
                            ?: android.media.AudioAttributes.CONTENT_TYPE_UNKNOWN
                    }
                }.onFailure { runCatching { controller.unregisterCallback(callback) } }
            }
        }
        publish()
    }

    private fun publish() {
        var playing: Session? = null
        var paused: Session? = null
        for (session in tracked.values) {
            if (!isMusic(session)) continue
            val state = session.state
            when (state?.state) {
                PlaybackState.STATE_PLAYING -> if (playing == null || state.lastPositionUpdateTime >
                    (playing.state?.lastPositionUpdateTime ?: 0L)) playing = session
                PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING -> {
                    fun priority(s: Session): Long = if (s.controller.packageName == current?.packageName)
                        Long.MAX_VALUE else s.state?.lastPositionUpdateTime ?: 0L
                    if (paused == null || priority(session) > priority(paused)) paused = session
                }
                else -> Unit
            }
        }
        val selected = playing ?: paused
        if (selected != null) {
            handler.removeCallbacks(clear)
            clearScheduled = false
            val controller = selected.controller
            val state = selected.state
            val metadata = selected.metadata
            val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
            val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            if (!selected.artworkResolved || selected.resolvedMetadata !== metadata) {
                val previous = current?.takeIf {
                    it.packageName == controller.packageName && it.title == title && it.artist == artist
                }?.artwork
                val incoming = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: previous
                // Compare a newly delivered cover once, rather than comparing its pixels
                // again on every play/pause callback for the same metadata parcel.
                selected.resolvedArtwork = if (incoming !== previous && incoming != null && previous != null &&
                    runCatching { incoming.sameAs(previous) }.getOrDefault(false)) previous else incoming
                selected.resolvedMetadata = metadata
                selected.artworkResolved = true
            }
            val next = Playing(controller.packageName, title, artist, selected.resolvedArtwork,
                state?.state == PlaybackState.STATE_PLAYING ||
                    (state?.state == PlaybackState.STATE_BUFFERING && current?.isPlaying == true),
                state?.actions ?: 0L)
            currentToken = controller.sessionToken
            if (next != current) { current = next; listener?.invoke(next) }
        } else {
            // Give transient track changes one grace period. Repeated empty updates must
            // not extend it indefinitely and leave a destroyed session on screen.
            if (current != null) {
                if (!clearScheduled) { clearScheduled = true; handler.postDelayed(clear, 900L) }
            } else listener?.invoke(null)
        }
    }

    /** Only explicit button presses reach transportControls. Never auto-start a session. */
    fun transport(command: String): Boolean {
        val session = tracked[currentToken] ?: return false
        val controller = session.controller
        val action = when (command) {
            "previous" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
            "next" -> PlaybackState.ACTION_SKIP_TO_NEXT
            else -> if (current?.isPlaying == true) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
        }
        val supported = session.state?.actions ?: 0L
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
        tracked.remove(token)?.let { runCatching { it.controller.unregisterCallback(it.callback) } }
    }

    fun stop() {
        handler.removeCallbacks(clear)
        clearScheduled = false
        handler.removeCallbacks(retry)
        runCatching { app.contentResolver.unregisterContentObserver(accessChanged) }
        detachSessionListener()
        tracked.keys.toList().forEach(::remove)
        listener = null
        current = null
        currentToken = null
        retryDelay = 1_000L
    }

    companion object {
        private val MUSIC_APPS = setOf("com.spotify.tv.android", "com.spotify.music",
            "com.amazon.bueller.music", "com.amazon.mp3", "com.apple.android.music",
            "com.deezer.android.tv", "com.deezer.android.app", "com.pandora.android.atv",
            "com.pandora.android", "com.tidal.tv", "com.aspiro.tidal",
            "com.google.android.apps.youtube.music", "com.soundcloud.android",
            "com.clearchannel.iheartradio.controller", "tunein.player", "radiotime.player",
            "com.sirius", "tv.plex.labs.plexamp", "com.qobuz.music", "com.audiomack",
            "deezer.android.tv", "com.napster.android")
        // Video apps that publish artist-like metadata (e.g. a channel name) on their sessions.
        private val VIDEO_APPS = setOf("com.google.android.youtube.tv", "com.google.android.youtube",
            "com.amazon.firetv.youtube", "com.amazon.firetv.youtube.tv", "com.google.android.youtube.tvkids",
            "com.netflix.ninja", "tv.twitch.android.app", "tv.twitch.android.viewer",
            "com.plexapp.android", "com.amazon.tv.launcher")
    }
}
