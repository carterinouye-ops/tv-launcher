package com.carter.glasslauncher.ui

import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.text.format.DateFormat
import android.util.Log
import android.widget.Toast
import com.carter.glasslauncher.util.ClockDistanceField
import com.carter.glasslauncher.util.ClockNumerals
import androidx.core.view.doOnLayout
import androidx.core.view.doOnPreDraw
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.carter.glasslauncher.R
import com.carter.glasslauncher.BuildConfig
import com.carter.glasslauncher.data.AccentColorCache
import android.opengl.GLSurfaceView
import android.view.View
import android.view.KeyEvent
import com.carter.glasslauncher.data.AppArtLoader
import com.carter.glasslauncher.data.AppInfo
import com.carter.glasslauncher.data.BrandCatalog
import com.carter.glasslauncher.data.EpisodeNews
import com.carter.glasslauncher.data.EpisodeNewsRepository
import com.carter.glasslauncher.data.ShowCandidate
import com.carter.glasslauncher.data.TmdbArtworkRepository
import com.carter.glasslauncher.data.WatchHistoryRepository
import com.carter.glasslauncher.data.InstalledAppsRepository
import com.carter.glasslauncher.data.TileOrderPrefs
import com.carter.glasslauncher.databinding.ActivityMainBinding
import com.carter.glasslauncher.service.HomeRedirectAccessibilityService
import com.carter.glasslauncher.ui.adapter.AppTileAdapter
import com.carter.glasslauncher.util.AccessibilityHealer
import com.carter.glasslauncher.util.FireTvIntents
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.util.ScrimDrawable
import com.carter.glasslauncher.util.StackBlur
import com.carter.glasslauncher.util.applyGlassShadowOnly
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.util.Calendar
import java.util.Date

/**
 * Apple-TV style home screen: rotating photo wallpaper, a greeting, a sliding segmented
 * nav, and a frosted dock of apps along the bottom.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var appsRepo: InstalledAppsRepository
    private lateinit var tilePrefs: TileOrderPrefs
    private lateinit var accentCache: AccentColorCache
    private lateinit var wallpaper: WallpaperController
    private lateinit var watchHistory: WatchHistoryRepository
    private lateinit var episodeNews: EpisodeNewsRepository
    private lateinit var episodeArt: TmdbArtworkRepository
    private lateinit var spotlightController: SpotlightController
    private lateinit var musicObserver: MusicPlaybackObserver
    private lateinit var musicPlayer: MusicPlayerController
    private lateinit var musicIsland: MusicIslandController
    private lateinit var streamingBrowser: StreamingBrowserController
    private lateinit var continueCard: ContinueCardController

    private val glassRenderer = GlassRenderer()
    private lateinit var inputMorph: InputMorphController
    private var inputHoverJob: Job? = null
    private var inputMorphProgress = 0f
    private var inputWidgetHandoff = false

    /** Small CPU copy for native ink contrast; the GL renderer owns its textures. */
    private var readabilityBackdrop: android.graphics.Bitmap? = null
    private lateinit var dockAdapter: AppTileAdapter

    /** Id of the tile currently picked up for rearranging, or null. */
    private var heldTileId: String? = null

    /** Guards against a slow lookup landing after the cursor has moved on. */
    private var spotlightRequest = 0
    private var spotlightJob: Job? = null
    private var spotlightPackage: String? = null
    // Reuse decoded artwork across hovers without retaining an unbounded bitmap history.
    private val artworkCache = object : android.util.LruCache<String, android.graphics.Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }

    private var focusedDockApp: AppInfo? = null
    private var idleClockJob: Job? = null
    private var idleClockShowing = false
    private var launcherActive = false
    private var syncGlassGeometry: ((Boolean) -> Boolean)? = null
    private val musicVisibleRect = android.graphics.Rect()
    private var musicPlaying = false
    private var audioRequestInFlight = false
    private val audioAccess by lazy { com.carter.glasslauncher.util.MusicAudioAccess(this) }
    private val musicAudioPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        audioRequestInFlight = false
        audioAccess.onResult(granted)
        if (granted && ::binding.isInitialized) binding.nav.refreshMusicAudioCapture()
    }

    private fun ensureMusicAudioAccess() {
        if (!launcherActive || !musicPlaying || audioRequestInFlight) return
        if (audioAccess.shouldRequest()) {
            audioRequestInFlight = true
            musicAudioPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun onMusicPlayback(state: MusicPlaybackObserver.Playing?) {
        musicPlaying = state?.isPlaying == true
        musicPlayer.bind(state)
        musicIsland.onMusicChanged(state)
        ensureMusicAudioAccess()
    }


    /** Remote input restarts the idle countdown, including repeats on the same tile. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (!launcherActive) return
        val restorePreview = idleClockShowing
        idleClockShowing = false
        restartIdleClockTimer()
        if (restorePreview) binding.root.post {
            if (launcherActive && !idleClockShowing && binding.dockRow.hasFocus())
                focusedDockApp?.let { showSpotlightFor(it) }
        }
    }

    private fun restartIdleClockTimer() {
        idleClockJob?.cancel()
        idleClockJob = lifecycleScope.launch {
            delay(20_000L)
            if (!launcherActive) return@launch
            if ((::musicPlayer.isInitialized && musicPlayer.isActive) || spotlightController.hasActionFocus || continueCard.hasActionFocus || (::streamingBrowser.isInitialized && streamingBrowser.isActive)) { restartIdleClockTimer(); return@launch }
            // Let a held tile or an open dialog finish without stealing its focus.
            if (heldTileId != null || !hasWindowFocus()) {
                restartIdleClockTimer()
                return@launch
            }
            idleClockShowing = true
            spotlightRequest++
            spotlightJob?.cancel()
            inputHoverJob?.cancel()
            if (inputMorph.isOpen) {
                inputMorph.close(restoreNavFocus = false)
                binding.nav.focusSegment(NAV_HOME)
            }
            spotlightController.show(null)
            continueCard.hide()
        }
    }

    /** 0 = the card is the clock's glyphs, 1 = the card is the widget panel. */
    private var cardMorphProgress = 0f
    private var clockMaskGeneration = 0
    private var clockMaskRefreshQueued = false
    private var clockMaskJob: Job? = null
    private var clockCacheTrimJob: Job? = null
    private var clockMaskKey: ClockMaskKey? = null
    private val clockNumerals = ClockNumerals.Cache()
    private data class ClockMaskKey(
        val text: String, val width: Int, val height: Int, val textSize: Float,
        val typeface: android.graphics.Typeface?, val textScaleX: Float, val letterSpacing: Float,
        val paintFlags: Int, val color: Int, val features: String?, val variations: String?,
        val padding: List<Int>, val groups: List<Float>
    )
    private var resumeWorkJob: Job? = null
    private var appsLoadJob: Job? = null
    private var appsDirty = true
    private val dirtyAppArtwork = mutableSetOf<String>()
    private var appsGeneration = 0
    private val packagesChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val pkg = intent?.data?.schemeSpecificPart
            if (intent?.action == Intent.ACTION_PACKAGE_CHANGED && pkg != null) {
                val components = intent.getStringArrayExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST)
                // Fire OS repeatedly toggles background receivers. Only activity or
                // whole-package changes can alter this launcher's app list.
                if (!components.isNullOrEmpty() && components.none { name ->
                    name == pkg || runCatching {
                        packageManager.getActivityInfo(android.content.ComponentName(pkg, name),
                            android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS or
                                android.content.pm.PackageManager.MATCH_DIRECT_BOOT_AWARE or
                                android.content.pm.PackageManager.MATCH_DIRECT_BOOT_UNAWARE)
                    }.isSuccess
                }) return
            }
            appsDirty = true; appsGeneration++
            pkg?.let {
                AppArtLoader.invalidate(it)
                if (::accentCache.isInitialized) accentCache.invalidate(it)
                dirtyAppArtwork.add(it)
            }
            if (launcherActive) loadApps()
        }
    }

    /** The held tile's holder, kept so focus can follow the tile itself across moves. */
    private var heldHolder: AppTileAdapter.ViewHolder? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        appsRepo = InstalledAppsRepository(this)
        tilePrefs = TileOrderPrefs(this)
        ContextCompat.registerReceiver(this, packagesChanged, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(this, packagesChanged, IntentFilter().apply {
            addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE)
            addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE)
            addAction(Intent.ACTION_LOCALE_CHANGED)
        }, ContextCompat.RECEIVER_EXPORTED)
        accentCache = AccentColorCache(this)
        watchHistory = WatchHistoryRepository(this)
        episodeNews = EpisodeNewsRepository(this)
        episodeArt = TmdbArtworkRepository(this)

        com.carter.glasslauncher.gl.GlShader.cacheDirectory = java.io.File(cacheDir,"gl-programs")
        binding.glGlass.setEGLContextClientVersion(3)
        // This is a 2D renderer: depth and stencil buffers only waste bandwidth.
        // RGBA, not RGBX: this TV's MediaTek composer only takes RGBA layers directly. An
        // RGBX surface fell back to GPU composition, an extra full-screen copy on every
        // glass frame (60 a second while music plays) that starved the UI of GPU time.
        binding.glGlass.setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        binding.glGlass.holder.setFormat(android.graphics.PixelFormat.RGBA_8888)
        binding.glGlass.preserveEGLContextOnPause = true
        // Render the glass and wallpaper at the full 1080p canvas resolution.
        binding.glGlass.holder.setFixedSize(GL_SURFACE_WIDTH, GL_SURFACE_HEIGHT)
        binding.glGlass.setRenderer(glassRenderer)
        binding.glGlass.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        wallpaper = WallpaperController(
            context = this,
            top = binding.wallpaperA,
            bottom = binding.wallpaperB,
            tint = binding.wallpaperTint
        )
        wallpaper.onWallpaperReady = { bitmap -> uploadWallpaperToGl(bitmap) }

        // Screen gradients are disabled in both the native overlay and the GL passes.
        binding.wallpaperScrim.visibility = View.GONE
        // Share the dock outline with its shader geometry.
        val dockCornerDp = resources.getDimension(R.dimen.dock_corner) / resources.displayMetrics.density
        binding.dock.applyGlassShadowOnly(dockCornerDp, GLASS_ELEVATION_DP)
        // Tiles keep their own rounded clipping. Their soft lift shadows need to
        // fade beyond the glass strip rather than stop at its rounded outline.
        binding.dock.clipToOutline = false
        // The dock is one transmitted glass surface. Separate app-following top
        // and bottom light strips would paint extra contours into that surface.
        // Deliberate exception, not drift: the centre card is flattened on request. It
        // keeps the shared blur and lens, and gives up only the cues that make a panel
        // read as a raised, thick-edged object.
        binding.clockCard.applyGlassShadowOnly(CLOCK_CORNER_DP, CARD_ELEVATION_DP)
        spotlightController = SpotlightController(
            card = binding.clockCard,
            clockContent = binding.clockContent,
            spotlightContent = binding.spotlightContent,
            artFrame = binding.spotlightArtFrame,
            art = binding.spotlightArt,
            badge = binding.spotlightBadge,
            title = binding.spotlightTitle,
            subtitle = binding.spotlightSubtitle,
            status = binding.spotlightStatus,
            progress = binding.spotlightProgress,
            button = binding.spotlightButton,
            onLaunch = ::startActivitySafely,
            onReturnToDock = ::returnToSpotlightApp,
            onNavigateUp = {
                if (::musicIsland.isInitialized && musicIsland.hasMusicNavigation)
                    musicIsland.focusNavigation(NAV_HOME)
                else binding.nav.focusSegment(NAV_HOME)
            },
            onMorphProgress = { progress -> onCardMorphProgress(progress) }
        )
        continueCard = ContinueCardController(binding.root, binding.dock, binding.clockCard,
            binding.glGlass, glassRenderer, onLaunch = ::startActivitySafely,
            onReturnToDock = ::returnToSpotlightApp,
            onNavigateUp = {
                if (::musicIsland.isInitialized && musicIsland.hasMusicNavigation)
                    musicIsland.focusNavigation(NAV_HOME)
                else binding.nav.focusSegment(NAV_HOME)
            })
        syncGlassGeometryEachFrame()
        // The clock text itself is not drawn: the shader paints its silhouette in glass.
        binding.clockTime.alpha = 0f
        scheduleClockMaskRefresh()
        binding.clockTime.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) scheduleClockMaskRefresh()
        }
        binding.clockTime.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = scheduleClockMaskRefresh()
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) = Unit
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) = Unit
        })
        setupNav()
        setupDock()
        setupBackButton()
        binding.root.viewTreeObserver.addOnGlobalLayoutListener {
            LauncherInk.dark = binding.nav.usesDarkInk
            LauncherInk.apply(binding.root)
        }
        binding.nav.onAudioAccessMissing = ::ensureMusicAudioAccess
        musicObserver = MusicPlaybackObserver(this)
        musicIsland = MusicIslandController(binding.root, binding.nav, binding.musicDot,
            binding.musicDroplet, glassRenderer, binding.glGlass,
            onNavigationFocused = { index ->
                binding.nav.setSelected(index)
                inputHoverJob?.cancel()
                showSpotlightFor(null)
                if (index == NAV_INPUTS) inputHoverJob = lifecycleScope.launch {
                    delay(HOVER_INTENT_MS)
                    while (inputWidgetHandoff) delay(16)
                    if (hasWindowFocus() && musicIsland.focusedNavigationSegment() == NAV_INPUTS) inputMorph.open()
                } else inputMorph.close(restoreNavFocus = false)
            },
            onNavigationChosen = { index -> binding.nav.onSegmentChosen?.invoke(index) },
            onNavigationDown = { index ->
                if (binding.nav.onSegmentDown?.invoke(index) != true) binding.dockRow.requestFocus()
            }, resumeMusic = { musicObserver.transport("toggle") }) { _ ->
            if (::musicPlayer.isInitialized) musicPlayer.open()
        }
        musicPlayer = MusicPlayerController(binding.root, binding.nav, binding.clockCard, binding.musicDot, binding.dock,
            glassRenderer, binding.glGlass, musicObserver,
            prepareClock = {
                spotlightRequest++; spotlightJob?.cancel(); inputHoverJob?.cancel()
                inputMorph.close(restoreNavFocus = false)
                spotlightController.show(null)
                continueCard.hide()
            },
            clockReady = { cardMorphProgress <= .001f && inputMorphProgress <= .001f },
            onActiveChanged = musicIsland::setPlayerActive,
            focusDock = { binding.dockRow.requestFocus() },
            backdropLuminance = ::glassBackdropLuminance)
        binding.nav.onMusicDown = { binding.dockRow.requestFocus() }
        streamingBrowser = StreamingBrowserController(binding.root, binding.dock,
            binding.nav.parent as View, binding.clockCard, binding.glGlass, glassRenderer, lifecycleScope,
            prepare = {
                // The spotlight card rides up with home in the same swipe; collapsing it
                // first would add a separate step before the swipe and a re-form after it.
                spotlightRequest++; spotlightJob?.cancel(); inputHoverJob?.cancel()
                inputMorph.close(restoreNavFocus = false)
                musicIsland.onDockFocus()
            }, returnToDock = ::returnToSpotlightApp, openApp = ::startActivitySafely,
            clockRest = { continueCard.clockRestY }, onLift = { lift ->
                continueCard.setSwipeLift(lift)
                // Translation leaves isShown=true. Stop the audio/animation driver once
                // the pill has left the window; re-entering Home reconnects it automatically.
                val visible=launcherActive && binding.nav.getGlobalVisibleRect(musicVisibleRect) &&
                    musicVisibleRect.intersect(0,0,resources.displayMetrics.widthPixels,resources.displayMetrics.heightPixels)
                binding.nav.setMusicSurfaceVisible(visible)
            })
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.DEBUG && intent.getBooleanExtra("export_glass_assets", false)) {
            intent.removeExtra("export_glass_assets")
            glassRenderer.exportPanelDirectory = java.io.File(filesDir, "glass-assets")
        }
        // Private experiment entry; account history is not used by the dock until verified.
        if (BuildConfig.DEBUG && intent.getBooleanExtra("connect_hulu", false)) {
            intent.removeExtra("connect_hulu")
            startActivity(Intent(this, HuluAccountActivity::class.java))
        }
        launcherActive = true
        com.carter.glasslauncher.GlassLauncherApp.instance.homeResumed = true
        binding.nav.setMusicSurfaceVisible(true)
        if (::streamingBrowser.isInitialized) streamingBrowser.resume()
        clockCacheTrimJob?.cancel()
        if (binding.root.width > 0) syncGlassGeometry?.invoke(true)
        binding.glGlass.onResume()
        binding.glGlass.requestRender()
        scheduleClockMaskRefresh()
        wallpaper.start()
        if (dockAdapter.itemCount == 0) loadApps()
        else binding.dockRow.post {
            if (launcherActive && binding.dockRow.hasFocus()) focusedDockApp?.let(::showSpotlightFor)
        }
        // Returning from an Intent should leave the nav resting on Home again.
        binding.nav.setSelected(NAV_HOME)
        idleClockShowing = false
        restartIdleClockTimer()
        // Show the retained Home first; binder queries and revalidation follow it.
        resumeWorkJob?.cancel()
        resumeWorkJob = lifecycleScope.launch {
            delay(120)
            if (!launcherActive) return@launch
            AccessibilityHealer.ensureEnabled(this@MainActivity)
            inputMorph.start()
            musicObserver.start(::onMusicPlayback)
            loadApps()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        launcherActive = false
        com.carter.glasslauncher.GlassLauncherApp.instance.homeResumed = false
        binding.nav.setMusicSurfaceVisible(false)
        AccessibilityHealer.ensureEnabled(this)
        resumeWorkJob?.cancel(); appsLoadJob?.cancel(); clockMaskJob?.cancel()
        // The completed glass field is sufficient for an unchanged warm return.
        // Release numeral working data while another app owns the screen.
        clockCacheTrimJob = lifecycleScope.launch(Dispatchers.Default) {
            synchronized(clockNumerals) { ensureActive(); clockNumerals.clear() }
        }
        streamingBrowser.pause()
        musicObserver.stop()
        musicPlayer.stop()
        musicIsland.stop()
        launcherActive = false
        idleClockJob?.cancel()
        inputHoverJob?.cancel()
        inputWidgetHandoff = false
        inputMorph.stop()
        inputHoverJob?.cancel()
        wallpaper.stop()
        spotlightRequest++
        spotlightJob?.cancel()
        spotlightController.stop()
        continueCard.hide(immediate = true)
        if (heldTileId != null) endRearrange()
        binding.dockRow.stopScroll()
        binding.dockRow.snapToPage()
        artworkCache.evictAll()
        binding.glGlass.queueEvent { glassRenderer.trimForBackground() }
        binding.glGlass.onPause()
        // The last in-flight GL frame can write its old animated bounds after UI
        // cleanup. Publish a complete resting pose after that thread has stopped.
        if (binding.root.width > 0) syncGlassGeometry?.invoke(true)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(packagesChanged)
        wallpaper.release()
        spotlightController.dispose()
        continueCard.dispose()
        streamingBrowser.dispose()
        readabilityBackdrop?.recycle()
        readabilityBackdrop = null
    }

    // region setup

    private fun setupBackButton() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::streamingBrowser.isInitialized && streamingBrowser.close()) return
                if (::musicPlayer.isInitialized && musicPlayer.close()) return
                if (spotlightController.hasActionFocus || continueCard.hasActionFocus) { returnToSpotlightApp(); return }
                if (inputWidgetHandoff) {
                    spotlightRequest++
                    spotlightJob?.cancel()
                    spotlightController.show(null)
                    binding.nav.focusSegment(NAV_HOME)
                } else if (inputMorph.isOpen) inputMorph.close()
                else if (::musicIsland.isInitialized) musicIsland.closeNavigation()
            }
        })
    }

    private fun setupNav() {
        inputMorph = InputMorphController(binding.root, binding.nav, binding.clockCard, binding.dock, lifecycleScope,
            onProgress = { progress ->
                inputMorphProgress = progress
                updateSpotlightReveal()
                binding.root.postInvalidateOnAnimation()
            },
            onChoose = { input ->
                startActivitySafely(Intent(this, HdmiInputActivity::class.java)
                    .putExtra(HdmiInputActivity.EXTRA_INPUT_ID, input.id))
            },
            onExitToDock = { binding.dockRow.requestFocus() },
            focusNavigation = { index ->
                if (::musicIsland.isInitialized && musicIsland.hasMusicNavigation) musicIsland.focusNavigation(index)
                else binding.nav.focusSegment(index)
            },
            focusedNavigation = {
                if (::musicIsland.isInitialized && musicIsland.hasMusicNavigation) musicIsland.focusedNavigationSegment()
                else binding.nav.focusedSegment()
            },
            backdropLuminance = ::glassBackdropLuminance
        )
        binding.nav.onSegmentFocused = { index ->
            inputHoverJob?.cancel()
            if (index >= 0) {
                showSpotlightFor(null)
                binding.nav.setSelected(index)
                if (index != NAV_INPUTS) inputMorph.close(restoreNavFocus = false)
            }
            if (index == NAV_INPUTS) inputHoverJob = lifecycleScope.launch {
                delay(HOVER_INTENT_MS)
                while (inputWidgetHandoff) delay(16)
                if (hasWindowFocus() && binding.nav.focusedSegment() == NAV_INPUTS) inputMorph.open()
            }
        }
        binding.nav.onSegmentDown = { index ->
            if (index == NAV_INPUTS) {
                inputHoverJob?.cancel()
                showSpotlightFor(null)
                inputMorph.enterChoices()
                true
            } else false
        }
        binding.nav.setSegments(
            listOf(
                getString(R.string.nav_home),
                getString(R.string.nav_inputs),
                getString(R.string.nav_settings)
            )
        )
        binding.nav.onSegmentChosen = { index ->
            when (index) {
                NAV_HOME -> binding.dockRow.requestFocus()
                NAV_INPUTS -> { inputHoverJob?.cancel(); showSpotlightFor(null); inputMorph.enterChoices() }
                NAV_SETTINGS -> FireTvIntents.openSettings(this)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::streamingBrowser.isInitialized && streamingBrowser.isActive &&
            streamingBrowser.handleKey(event, binding.dockRow.hasFocus())) return true
        if (::streamingBrowser.isInitialized && !streamingBrowser.isActive &&
            event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            binding.dockRow.hasFocus() && !binding.dockRow.rearranging && !musicPlayer.isActive) {
            Log.i("StreamingBrowser", "Dock Down opens streaming page")
            streamingBrowser.open(); return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            binding.dockRow.hasFocus() && !binding.dockRow.rearranging && !musicPlayer.isActive) {
            if (::spotlightController.isInitialized && (continueCard.focusAction() || spotlightController.focusAction()))return true
            // Entry into navigation is semantic, not the nearest label above a tile:
            // right-hand dock apps must not land on Settings by spatial focus search.
            binding.nav.setSelected(NAV_HOME)
            if (::musicIsland.isInitialized && musicIsland.hasMusicNavigation)musicIsland.focusNavigation(NAV_HOME)
            else binding.nav.focusSegment(NAV_HOME)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun returnToSpotlightApp() {
        val index = focusedDockApp?.let { dockAdapter.indexOf(it.id) } ?: -1
        val tile = binding.dockRow.findViewHolderForAdapterPosition(index)?.itemView
            ?.findViewById<View>(R.id.tile_root)
        if (tile?.requestFocus() != true) binding.dockRow.requestFocus()
    }

    private fun setupDock() {
        dockAdapter = AppTileAdapter(
            scope = lifecycleScope,
            accentFor = { app -> accentCache.get(app.id) ?: colorFromSeed(app.id) },
            cachedAccentFor = { id -> accentCache.get(id) },
            onAccentExtracted = { id, color -> accentCache.putAll(mapOf(id to color)) },
            onClick = { app -> handleTileClick(app) },
            onLongPress = { app, _ -> beginRearrange(app) },
            onMenu = { app -> showTileContextMenu(app) },
            onFocused = { app ->
                if (::streamingBrowser.isInitialized && streamingBrowser.isActive) {
                    if (app != null) focusedDockApp = app
                    return@AppTileAdapter
                }
                if (app == null) {
                    // Tile focus-loss runs during the handoff, before the destination's
                    // focus state has settled. Do not drain its own Continue card here.
                    binding.root.post {
                        if (!binding.dockRow.hasFocus() && !continueCard.hasActionFocus &&
                            !spotlightController.hasActionFocus) showSpotlightFor(null)
                    }
                    return@AppTileAdapter
                }
                focusedDockApp = app
                if (::musicIsland.isInitialized) musicIsland.onDockFocus()
                if (!idleClockShowing) showSpotlightFor(app)
            }
        )
        // Paged, not keyline-scrolled: the dock advances a whole page of tiles at a time.
        binding.dockRow.itemsPerPage = RowMetrics.ITEMS_ACROSS
        binding.dockRow.adapter = dockAdapter
        binding.dockRow.onRearrangeRequested = {
            val position = binding.dockRow.focusedAdapterPosition()
            dockAdapter.itemAt(position)?.let { beginRearrange(it) }
        }
        binding.dockRow.onRearrangeMove = { direction -> moveHeldTile(direction) }
        binding.dockRow.onRearrangeCommit = { endRearrange() }
    }

    // endregion

    /**
     * Hands the GPU the wallpaper plus a blurred copy of it. The blur is still made once on
     * the CPU: it does not change between frames, and a real gaussian every frame would not
     * fit this device's budget. Everything that *does* change per frame -- the displacement,
     * the rim, the frost mix -- is evaluated in the shader.
     */
    private fun uploadWallpaperToGl(source: android.graphics.Bitmap) {
        lifecycleScope.launch {
            // Dim the photograph itself, not just its on-screen layer, so the glass
            // refracts the same slightly dimmer scene that surrounds it.
            val bitmap = withContext(Dispatchers.Default) {
                runCatching {
                    source.copy(android.graphics.Bitmap.Config.ARGB_8888, true).apply {
                        android.graphics.Canvas(this).drawColor(
                            android.graphics.Color.argb(WALLPAPER_DIM_ALPHA, 0, 0, 0))
                    }
                }.getOrNull()
            } ?: source
            val blurred = withContext(Dispatchers.Default) {
                runCatching {
                    StackBlur.blurAndDarken(
                        source = bitmap, downscale = 8, passes = 3, radius = 5, darkenAlpha = 0
                    )
                }.getOrNull()
            } ?: return@launch
            // The old canyon PNGs contain the previous bevel and screen shading.
            // Use this material for every wallpaper; the GPU backdrop cache still
            // keeps stationary panels from being shaded again every frame.
            readabilityBackdrop?.recycle()
            readabilityBackdrop = blurred.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            binding.nav.doOnLayout {
                binding.nav.setBackdropLuminance(readabilityBackdrop?.let { backdropLuminance(it, binding.nav) } ?: 0f)
                LauncherInk.dark = binding.nav.usesDarkInk
                LauncherInk.apply(binding.root)
                if (::inputMorph.isInitialized) inputMorph.refreshBackdropTone()
                if (::musicPlayer.isInitialized) musicPlayer.refreshBackdropTone()
                if (::musicIsland.isInitialized) musicIsland.refreshBackdropTone(::glassBackdropLuminance)
            }
            glassRenderer.setWallpaper(bitmap, blurred, false)
            binding.glGlass.requestRender()
            // The GL layer owns the wallpaper now; the ImageViews would only overdraw it.
            binding.wallpaperA.visibility = View.GONE
            binding.wallpaperB.visibility = View.GONE
        }
    }

    /** Normalize the top bar's chosen ink so every glass control uses the same tone. */
    @Suppress("UNUSED_PARAMETER")
    private fun glassBackdropLuminance(view: View): Float =
        if (binding.nav.usesDarkInk) 1f else 0f

    /** Mean luminance behind [view], using the GL layer's centre crop. */
    private fun backdropLuminance(blurred: android.graphics.Bitmap, view: View): Float {
        val w = binding.root.width; val h = binding.root.height
        if (w == 0 || h == 0 || view.width == 0 || view.height == 0) return 0f
        val location = IntArray(2).also { view.getLocationInWindow(it) }
        val scale = maxOf(w.toFloat() / blurred.width, h.toFloat() / blurred.height)
        val ox = (w - blurred.width * scale) / 2f; val oy = (h - blurred.height * scale) / 2f
        var sum = 0f
        for (j in 0 until 4) for (i in 0 until 8) {
            val x = ((location[0] + view.width * (i + .5f) / 8f - ox) / scale).toInt().coerceIn(0, blurred.width - 1)
            val y = ((location[1] + view.height * (j + .5f) / 4f - oy) / scale).toInt().coerceIn(0, blurred.height - 1)
            val c = blurred.getPixel(x, y)
            sum += (.2126f * android.graphics.Color.red(c) + .7152f * android.graphics.Color.green(c)
                + .0722f * android.graphics.Color.blue(c)) / 255f
        }
        return sum / 32f
    }

    /**
     * Shows what is waiting inside the app the cursor is sitting on, or returns the card
     * to the clock when the dock loses focus or that app has nothing to resume.
     *
     * Scoped to one app deliberately: the point of hovering Netflix is to see what is on
     * in Netflix, not whatever happened to be watched most recently anywhere.
     */
    private fun showSpotlightFor(app: AppInfo?) {
        if (!launcherActive && app != null) return
        if (::streamingBrowser.isInitialized && streamingBrowser.isActive) return
        if (::musicPlayer.isInitialized && musicPlayer.isActive) return
        val requestId = ++spotlightRequest
        spotlightJob?.cancel()
        val packageName = app?.packageName
        val streaming = app != null && app.packageName in STREAMING_PACKAGES
        spotlightPackage = packageName
        // The centre card stays the clock; resumable shows pull a small card out of the dock.
        spotlightController.show(null)
        if (!streaming) {
            continueCard.hide()
            if (app != null && inputMorph.isOpen) inputMorph.close(restoreNavFocus = false)
            return
        }
        if (inputMorph.isOpen) inputMorph.close(restoreNavFocus = false)
        spotlightJob = lifecycleScope.launch {
            delay(HOVER_INTENT_MS)
            // Local playback history first; enrichment must never hold up the card.
            val local = runCatching { resolveSpotlightFor(app!!.packageName, enrich = false) }.getOrNull()
            if (requestId != spotlightRequest) return@launch
            // Drain a previous app's card now rather than leave it over the wrong tile.
            if (local != null) showContinueCard(app!!, local) else continueCard.hide()
            // Finished shows only earn a card through the slower new-episode lookup. No watch
            // history at all means no card: an empty "open the app" card is just noise.
            val enriched = runCatching { resolveSpotlightFor(app!!.packageName) }.getOrNull()
            if (requestId != spotlightRequest) return@launch
            val spotlight = enriched ?: local
            if (spotlight != null) showContinueCard(app!!, spotlight)
        }
    }

    private fun showContinueCard(app: AppInfo, spotlight: Spotlight) {
        val index = dockAdapter.indexOf(app.id)
        val tile = binding.dockRow.findViewHolderForAdapterPosition(index)?.itemView ?: return
        continueCard.show(if (spotlight.launch != null) spotlight else spotlight.copy(launch = app.launchIntent), tile)
    }

    private suspend fun resolveSpotlightFor(packageName: String, enrich: Boolean = true): Spotlight? {
        val entry = runCatching { watchHistory.latestFor(packageName) }.getOrNull() ?: return null

        if (entry.title.isBlank()) return null
        val candidates = ShowCandidate(entry.title, entry.subtitle).names()
        val resolved = if (enrich) runCatching { episodeArt.resolve(candidates) }.getOrNull() else null
        val show = resolved?.name ?: candidates.lastOrNull() ?: entry.title
        val artwork = decodeArtwork(resolved?.artwork ?: episodeArt.cachedBackdrop(show)
            ?: if (enrich) episodeArt.backdropFor(show) else entry.artworkPath?.let { java.io.File(it) })
        val numbering = seasonEpisodeIn(entry.title) ?: seasonEpisodeIn(entry.subtitle)

        val partWatched = entry.durationMs > 0 &&
            entry.positionMs > MIN_PROGRESS_MS &&
            entry.positionMs < entry.durationMs * WATCHED_THRESHOLD
        if (partWatched || entry.durationMs <= 0) {
            val remaining = (entry.durationMs - entry.positionMs).coerceAtLeast(0)
            return Spotlight(
                continueWatching = true,
                show = show,
                season = numbering?.first,
                episode = numbering?.second,
                minutesLeft = if (entry.durationMs > 0) (remaining / 60_000L).toInt().coerceAtLeast(1) else null,
                progress = if (entry.durationMs > 0) entry.positionMs.toFloat() / entry.durationMs else null,
                artwork = artwork,
                launch = launchIntentFor(packageName, entry.deepLinkUri)
            )
        }

        // Finished or barely started: the local pass has no episode-news lookup.
        if (!enrich) return null
        val news = runCatching {
            episodeNews.latest(listOf(ShowCandidate(entry.title, entry.subtitle, packageName)))
        }.getOrNull() ?: return null
        if (news.upcoming) return null
        return Spotlight(
            continueWatching = false,
            show = news.show,
            season = news.season,
            episode = news.episode,
            minutesLeft = null,
            progress = null,
            artwork = decodeArtwork(episodeArt.backdropFor(news.show)) ?: artwork,
            launch = launchIntentFor(packageName, null)
        )
    }

    /**
     * Decodes the spotlight artwork off the main thread, downsampled to the frame it will
     * be shown in. Decoding it during bind stalled the UI thread right as the morph began.
     */
    private suspend fun decodeArtwork(file: java.io.File?): android.graphics.Bitmap? {
        if (file == null) return null
        val targetWidth = resources.getDimensionPixelSize(R.dimen.spotlight_art_width)
        return withContext(Dispatchers.Default) {
            val key = "${file.absolutePath}:${file.lastModified()}:${file.length()}:$targetWidth"
            artworkCache.get(key)?.let { return@withContext it }
            runCatching {
                val bounds = android.graphics.BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2
                android.graphics.BitmapFactory.decodeFile(
                    file.absolutePath,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                )?.also { artworkCache.put(key, it) }
            }.getOrNull()
        }
    }

    private fun launchIntentFor(packageName: String?, deepLink: String?): Intent? {
        deepLink?.let { uri ->
            return Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                .setPackage(packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (packageName.isNullOrBlank()) return null
        return packageManager.getLeanbackLaunchIntentForPackage(packageName)
            ?: packageManager.getLaunchIntentForPackage(packageName)
    }

    /** Pulls "S2E5" style numbering out of whatever the media session reported. */
    private fun seasonEpisodeIn(value: String?): Pair<Int, Int>? {
        if (value == null) return null
        val match = SEASON_EPISODE.find(value) ?: return null
        val season = match.groupValues[1].toIntOrNull() ?: return null
        val episode = match.groupValues[2].toIntOrNull() ?: return null
        return season to episode
    }

    /**
     * Pushes the panels' current bounds into the renderer before every frame that moves
     * them. This is what makes the glass live: while the card morphs, its rectangle changes
     * each frame and the shader re-refracts for the new shape instead of a baked image of
     * the old one being stretched.
     */
    /**
     * The card's glass is the clock's own glyphs at rest and a panel when expanded; this
     * slides between the two shapes. The drop shadow goes with it -- a rounded-rect shadow
     * under a set of floating numerals would give away a box that is not there.
     */
    private fun onCardMorphProgress(progress: Float) {
        cardMorphProgress = progress
        if (inputWidgetHandoff && progress >= 1f) {
            inputWidgetHandoff = false
            inputMorph.finishWidgetHandoff()
        } else if (inputWidgetHandoff && progress <= 0f && !spotlightController.isExpanded) {
            inputWidgetHandoff = false
            inputMorph.returnFromWidgetHandoff(binding.nav.focusedSegment() == NAV_INPUTS)
        }
        updateSpotlightReveal()
        val shadow = if (inputWidgetHandoff || spotlightController.isClockLiquid) {
            val t = ((progress - .82f) / .18f).coerceIn(0f, 1f)
            t * t * (3f - 2f * t)
        } else progress
        binding.clockCard.elevation =
            resources.displayMetrics.density * CARD_ELEVATION_DP * shadow
        // Geometry and morph amount are published together by the pre-draw listener.
        // Rendering here also would submit an obsolete frame before layout, doubling
        // GPU work during animation and putting the native UI behind the glass.
        binding.root.postInvalidateOnAnimation()
    }

    /**
     * Capture after layout, then build distances inside and between the clock's glyphs.
     * This field supplies both the liquid silhouette and the normals for clear refraction.
     */
    private fun scheduleClockMaskRefresh() {
        // TextWatcher's callback precedes TextView's new layout and auto-size pass.
        // Capturing there paints the new time using the previous digits' layout.
        clockMaskGeneration++
        if (clockMaskRefreshQueued) return
        clockMaskRefreshQueued = true
        binding.clockTime.doOnPreDraw {
            clockMaskRefreshQueued = false
            refreshClockMask()
        }
        binding.clockTime.invalidate()
    }

    private fun refreshClockMask() {
        val view = binding.clockTime
        if (view.width <= 0 || view.height <= 0) return
        val generation = clockMaskGeneration
        val text = view.text.toString()
        val numerals = ClockNumerals.layout(view)
        if (numerals != null) {
            if (view.autoSizeTextType != android.widget.TextView.AUTO_SIZE_TEXT_TYPE_NONE)
                view.setAutoSizeTextTypeWithDefaults(android.widget.TextView.AUTO_SIZE_TEXT_TYPE_NONE)
            if (view.textSize != numerals.style.size)
                view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, numerals.style.size)
        } else if (view.autoSizeTextType == android.widget.TextView.AUTO_SIZE_TEXT_TYPE_NONE) {
            // Keep the existing locale-aware TextClock path for non-Latin numerals.
            view.setAutoSizeTextTypeUniformWithConfiguration(64, 300, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            scheduleClockMaskRefresh()
            return
        }
        val colon = text.indexOf(':')
        val layout = view.layout
        val groupEdges = numerals?.groups ?: if (colon >= 0 && layout != null) {
            val offsets = intArrayOf(0, colon, colon + 1, text.length)
            FloatArray(4) { index ->
                ((view.compoundPaddingLeft + layout.getPrimaryHorizontal(offsets[index]) - view.scrollX) /
                    view.width).coerceIn(0f, 1f)
            }
        } else floatArrayOf(0.08f, 0.38f, 0.48f, 0.92f)
        val key = ClockMaskKey(text, view.width, view.height, numerals?.style?.size ?: view.textSize, view.typeface,
            view.textScaleX, view.letterSpacing, view.paintFlags, view.currentTextColor,
            view.fontFeatureSettings, view.fontVariationSettings,
            listOf(view.compoundPaddingLeft, view.compoundPaddingTop, view.compoundPaddingRight,
                view.compoundPaddingBottom, view.scrollX, view.scrollY), groupEdges.toList())
        if (key == clockMaskKey) {
            Log.d("LauncherResume", "Reused clock field")
            return
        }
        clockMaskJob?.cancel()
        clockMaskJob = lifecycleScope.launch {
            val source = if (numerals == null) runCatching {
                android.graphics.Bitmap.createBitmap(
                    view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888
                ).also { view.draw(android.graphics.Canvas(it)) }
            }.getOrNull() ?: return@launch else null

            val field = try {
                withContext(Dispatchers.Default) {
                    runCatching {
                        if (numerals != null) synchronized(clockNumerals) { clockNumerals.create(numerals) }
                        else ClockDistanceField.create(requireNotNull(source), groupEdges)
                    }.onFailure { Log.w("LauncherResume", "Clock field generation failed", it) }.getOrNull()
                }
            } finally { source?.recycle() } ?: return@launch

            if (generation != clockMaskGeneration) {
                return@launch
            }
            val location = IntArray(2)
            view.getLocationInWindow(location)
            glassRenderer.maskLeft = location[0].toFloat()
            glassRenderer.maskTop = location[1].toFloat()
            glassRenderer.maskRight = (location[0] + view.width).toFloat()
            glassRenderer.maskBottom = (location[1] + view.height).toFloat()
            glassRenderer.setMask(field)
            clockMaskKey = key
            Log.d("LauncherResume", "Built clock field: $text ${view.width}x${view.height}; new numerals=${if (numerals != null) clockNumerals.generated else -1}")
            binding.glGlass.requestRender()
        }
    }

    private fun updateSpotlightReveal() {
        val revealStart = if (inputWidgetHandoff) .88f else if (spotlightController.isClockLiquid) .90f else .72f
        val revealDuration = if (inputWidgetHandoff) .12f else if (spotlightController.isClockLiquid) .10f else .26f
        val t = ((cardMorphProgress - revealStart) / revealDuration).coerceIn(0f, 1f)
        binding.spotlightContent.alpha = t * t * (3f - 2f * t) *
            (if (inputWidgetHandoff) 1f else (1f - inputMorphProgress / 0.30f).coerceIn(0f, 1f))
    }

    private var clockMaskMoved = false
    private val clockRest = FloatArray(8)
    private val clockRestRect = android.graphics.Rect()

    private fun syncGlassGeometryEachFrame() {
        val panels = listOf(binding.nav, binding.clockCard, binding.dock)
        val radii = floatArrayOf(
            resources.displayMetrics.density * NAV_CORNER_DP,
            resources.displayMetrics.density * CLOCK_CORNER_DP,
            resources.getDimension(R.dimen.dock_corner)
        )
        val flatness = floatArrayOf(0f, 1f, 0f)   // only the centre card is flattened
        val location = IntArray(2)
        var trailInitialized = false
        syncGlassGeometry = { settle ->
            var changed = false
            panels.forEachIndexed { index, view ->
                // While the music player is active the renderer reshapes the nav panel into
                // the player on its own thread. Writing the nav's rectangle here too raced
                // with that, and a GL frame could draw the small pill instead of the card.
                // During the streaming swipe the renderer lifts home's glass from its resting rects.
                if (::streamingBrowser.isInitialized && streamingBrowser.isActive) return@forEachIndexed
                if (index == 0 && ::musicPlayer.isInitialized && musicPlayer.isActive) return@forEachIndexed
                view.getLocationInWindow(location)
                val panel = glassRenderer.panels[index]
                val left = location[0].toFloat()
                val top = location[1].toFloat()
                val right = left + view.width * view.scaleX
                val bottom = top + view.height * view.scaleY
                if (panel.left != left || panel.top != top ||
                    panel.right != right || panel.bottom != bottom
                ) {
                    changed = true
                }
                panel.left = left; panel.top = top
                panel.right = right; panel.bottom = bottom
                panel.cornerRadius = radii[index]
                panel.flatness = flatness[index]
            }
            // The clock shrinks and lifts while the continue card is up; its glyph mask
            // is placed in window space, so keep it on the clock's transformed rect.
            val clockMoved = binding.clockCard.scaleX != 1f || continueCard.clockRestY != 0f
            if ((clockMoved || clockMaskMoved) && glassRenderer.maskRight > glassRenderer.maskLeft &&
                !(::streamingBrowser.isInitialized && streamingBrowser.isActive)) {
                val time = binding.clockTime
                time.getLocationInWindow(location)
                val scale = binding.clockCard.scaleX
                glassRenderer.maskLeft = location[0].toFloat()
                glassRenderer.maskTop = location[1].toFloat()
                glassRenderer.maskRight = location[0] + time.width * scale
                glassRenderer.maskBottom = location[1] + time.height * scale
                changed = true
                clockMaskMoved = clockMoved
            }
            // Untransformed clock geometry: the renderer animates the room pose from it.
            (binding.clockCard.parent as View).getLocationInWindow(location)
            val clockView = binding.clockCard
            val restLeft = location[0] + clockView.left.toFloat(); val restTop = location[1] + clockView.top.toFloat()
            clockRestRect.set(0, 0, binding.clockTime.width, binding.clockTime.height)
            (clockView as android.view.ViewGroup).offsetDescendantRectToMyCoords(binding.clockTime, clockRestRect)
            clockRest[0] = restLeft; clockRest[1] = restTop
            clockRest[2] = restLeft + clockView.width; clockRest[3] = restTop + clockView.height
            clockRest[4] = restLeft + clockRestRect.left; clockRest[5] = restTop + clockRestRect.top
            clockRest[6] = restLeft + clockRestRect.right; clockRest[7] = restTop + clockRestRect.bottom
            glassRenderer.setClockRest(clockRest)
            val inputPanel = glassRenderer.panels[CARD_PANEL]
            if (inputPanel.inputProgress != inputMorphProgress) changed = true
            inputPanel.inputProgress = inputMorphProgress
            val transfer = if (inputWidgetHandoff) cardMorphProgress else -1f
            if (inputPanel.widgetTransfer != transfer) changed = true
            inputPanel.widgetTransfer = transfer
            val clockTransfer = if (spotlightController.isClockLiquid && inputMorphProgress <= 0f && !inputWidgetHandoff)
                cardMorphProgress else -1f
            if (inputPanel.clockTransfer != clockTransfer) changed = true
            inputPanel.clockTransfer = clockTransfer
            val inputOffsetY = if (::inputMorph.isInitialized) inputMorph.inputOffsetY else 0f
            if (inputPanel.inputOffsetY != inputOffsetY) changed = true
            inputPanel.inputOffsetY = inputOffsetY
            glassRenderer.displayDensity = resources.displayMetrics.density
            // The card's shape slides from the clock's glyphs to the widget's panel.
            val card = glassRenderer.panels[CARD_PANEL]
            val maskAmount = 1f - cardMorphProgress
            if (card.maskAmount != maskAmount) changed = true
            card.maskAmount = maskAmount

            // A damped copy of the card's rectangle, always chasing the real one. While
            // the card resizes the two separate, and the shader's smooth union stretches
            // between them; once it settles they coincide and the union does nothing.
            if (!trailInitialized || settle) {
                card.trailLeft = card.left
                card.trailTop = card.top
                card.trailRight = card.right
                card.trailBottom = card.bottom
                trailInitialized = true
            }
            // The clock's room transform is animated by the renderer itself; no liquid lag.
            if (clockMoved) {
                card.trailLeft = card.left; card.trailTop = card.top
                card.trailRight = card.right; card.trailBottom = card.bottom
            }
            card.trailLeft += (card.left - card.trailLeft) * TRAIL_DAMPING
            card.trailTop += (card.top - card.trailTop) * TRAIL_DAMPING
            card.trailRight += (card.right - card.trailRight) * TRAIL_DAMPING
            card.trailBottom += (card.bottom - card.trailBottom) * TRAIL_DAMPING
            val lag = kotlin.math.abs(card.left - card.trailLeft) +
                kotlin.math.abs(card.top - card.trailTop) +
                kotlin.math.abs(card.right - card.trailRight) +
                kotlin.math.abs(card.bottom - card.trailBottom)
            val previousFlow = card.flow
            card.flow = if (!inputWidgetHandoff && !spotlightController.isClockLiquid && lag > LAG_EPSILON) FLOW_PX else 0f
            if (card.flow != previousFlow) changed = true
            if (card.flow > 0f) {
                changed = true
                // requestRender updates only the GL surface, not this pre-draw listener.
                // Keep UI frames coming until the trailing shape has actually caught up.
                binding.root.postInvalidateOnAnimation()
            }
            glassRenderer.windowWidth = binding.root.width
            glassRenderer.windowHeight = binding.root.height
            glassRenderer.panelCount = panels.size + 1 // live music bead; zero bounds while inactive
            if (changed) binding.glGlass.requestRender()
            true
        }
        binding.root.viewTreeObserver.addOnPreDrawListener { syncGlassGeometry?.invoke(false) ?: true }
    }

    // region content

    private fun loadApps(force: Boolean = false) {
        if (force) { appsDirty = true; appsGeneration++ }
        if (!appsDirty || appsLoadJob?.isActive == true) return
        appsLoadJob = lifecycleScope.launch {
            do {
                val generation = appsGeneration
                val apps = appsRepo.loadApps()
                if (!launcherActive) return@launch
                if (generation != appsGeneration) continue
                dockAdapter.submit(apps)
                dirtyAppArtwork.forEach(dockAdapter::refreshArtwork)
                dirtyAppArtwork.clear()
                appsDirty = false
                Log.d("LauncherResume", "Discovered ${apps.size} apps")
                binding.dockRow.post {
                    if (!launcherActive) return@post
                    if (binding.dockRow.hasFocus()) focusedDockApp?.let(::showSpotlightFor)
                    binding.dockRow.prewarmTiles()
                    if (::streamingBrowser.isInitialized) streamingBrowser.prewarm()
                }
            } while (appsDirty && launcherActive)
        }
    }

    // endregion

    // region rearrange

    /**
     * Holding OK picks a tile up; left/right then carry it along the dock and OK puts it
     * down. The order is written to prefs on release.
     */
    private fun beginRearrange(app: AppInfo) {
        if (app.id == AppInfo.ID_FIRE_TV_HOME) return
        if (heldTileId != null) return
        val position = dockAdapter.indexOf(app.id)
        val holder = binding.dockRow.findViewHolderForAdapterPosition(position)
                as? AppTileAdapter.ViewHolder ?: return
        heldTileId = app.id
        heldHolder = holder
        binding.dockRow.rearranging = true
        binding.rowTitle.setText(R.string.rearrange_hint)
        holder.setPickedUp(true)
    }

    private fun moveHeldTile(direction: Int) {
        val id = heldTileId ?: return
        val from = dockAdapter.indexOf(id)
        if (from < 0) return
        val to = from + direction
        val held = heldHolder ?: return
        if (!dockAdapter.moveItem(from, to)) return
        binding.dockRow.carryHeldTileTo(to, held.itemView)
    }

    private fun endRearrange() {
        if (heldTileId == null) return
        heldHolder?.setPickedUp(false)
        heldHolder = null
        heldTileId = null
        binding.dockRow.rearranging = false
        binding.dockRow.snapToPage()
        binding.rowTitle.text = ""
        // The Fire TV Home tile is appended by the repository and never ordered, so it is
        // kept out of the saved arrangement.
        tilePrefs.setCustomOrder(
            dockAdapter.currentIds().filterNot { it == AppInfo.ID_FIRE_TV_HOME }
        )
    }

    // endregion

    // region actions

    private fun startActivitySafely(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't start $intent", e)
            Toast.makeText(this, R.string.toast_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleTileClick(app: AppInfo) {
        if (app.id == AppInfo.ID_XBOX_HDMI) {
            startActivity(Intent(this, HdmiInputActivity::class.java))
            return
        }
        if (app.id == AppInfo.ID_FIRE_TV_HOME) {
            HomeRedirectAccessibilityService.pauseRedirectFor(this, 60_000L)
            val intent = packageManager
                .getLaunchIntentForPackage(HomeRedirectAccessibilityService.AMAZON_HOME_PACKAGE)
            if (intent != null) startActivity(intent)
            else Toast.makeText(this, "Amazon home launcher not found", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = app.launchIntent ?: return
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't open ${app.label}", e)
            Toast.makeText(this, "Couldn't open ${app.label}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTileContextMenu(app: AppInfo) {
        if (app.id == AppInfo.ID_FIRE_TV_HOME) return
        // Moving is done by holding OK on the tile itself.
        val options = mutableListOf(
            getString(R.string.context_hide),
            getString(R.string.context_unhide)
        )
        if (BuildConfig.DEBUG && app.packageName == "com.hulu.plus") {
            options += "Test Hulu watch history"
        }
        AlertDialog.Builder(this)
            .setTitle(app.label)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> hideTile(app)
                    1 -> unhideTiles()
                    2 -> startActivity(Intent(this, HuluAccountActivity::class.java))
                }
            }
            .show()
    }

    private fun hideTile(app: AppInfo) {
        tilePrefs.hide(app.id)
        Toast.makeText(this, R.string.toast_hidden, Toast.LENGTH_LONG).show()
        loadApps(force = true)
    }

    private fun unhideTiles() {
        tilePrefs.unhideAll()
        loadApps(force = true)
    }

    // endregion

    private fun colorFromSeed(seed: String): Int {
        val hue = (seed.hashCode() and 0xFF).toFloat() / 255f * 360f
        return android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.65f))
    }

    companion object {
        private val STREAMING_PACKAGES = com.carter.glasslauncher.data.StreamingServices.packages
        private const val TAG = "MainActivity"
        private const val CLOCK_CORNER_DP = 30f
        private const val NAV_CORNER_DP = 17.6f

        /** Index of the centre card within the panel list handed to the renderer. */
        private const val CARD_PANEL = 1

        /** How fast the trailing rectangle chases the real one. Lower is more viscous. */
        private const val TRAIL_DAMPING = 0.22f

        /** Smoothing radius of the union between leading and trailing shapes, in px. */
        private const val FLOW_PX = 46f

        /** Below this the two have converged and the union is switched off. */
        private const val LAG_EPSILON = 1.5f
        private const val GL_SURFACE_WIDTH = 1920
        private const val GL_SURFACE_HEIGHT = 1080

        /**
         * How much of the blurred copy shows through the middle of each panel, and how
         * hard that copy is blurred. Mirrored into the GL renderer's uniforms.
         * High: these panels are a backdrop blur, so the middle is almost entirely the
         * defocused wallpaper. Costs nothing per frame -- it is baked into each panel's
         * cached composite when the wallpaper loads.
         */
        private const val GLASS_CENTRE_FROST = 0.9f

        /**
         * The card enlarges what is behind it, so wallpaper lines crossing its edge break
         * rather than running straight through. Deliberately only the card: the nav and
         * dock still register with the wallpaper.
         */
        /** Shared by every glass panel; mirrored into GlassRenderer. */
        private const val GLASS_ELEVATION_DP = 8f
        /** Black laid over the wallpaper photograph: 26/255 dims it by about 10%. */
        private const val WALLPAPER_DIM_ALPHA = 26
        // Hover intent before Inputs opens or a continue card rises: above the remote's
        // ~50 ms key repeat, so holding a direction still passes through without flicker.
        private const val HOVER_INTENT_MS = 60L
        private const val GLASS_MAGNIFY = 1.12f
        private const val GLASS_BARREL = 0.42f
        private const val GLASS_DRIFT = 5f

        /** A thick, lit rim rather than a flat one. */
        private const val GLASS_RIM_REFRACTION = 0.8f
        private const val GLASS_EDGE_DARKEN = 0.2f

        /**
         * The centre card keeps a flat *face* -- even border, no bevel, a rim that barely
         * bends or darkens -- but sits higher than the other panels so it still reads as
         * lifted off the wallpaper. Edge treatment and drop shadow are separate things:
         * flattening the first does not require giving up the second.
         */
        private const val CARD_ELEVATION_DP = 16f
        private const val CARD_RIM_REFRACTION = 0.25f
        private const val CARD_EDGE_DARKEN = 0.03f

        /**
         * Only a touch. Draining the colour was what made the panels read as grey: a
         * backdrop blur is supposed to show the wallpaper's own colours, just defocused.
         * Enough here to stop the three drifting far apart in tint, no more.
         */
        private const val GLASS_NEUTRALISE = 0.15f
        private const val NAV_HOME = 0
        private const val NAV_INPUTS = 1
        private const val NAV_SETTINGS = 2
        /** Below this, "continue watching" is really "just started it by accident". */
        private const val MIN_PROGRESS_MS = 60_000L

        /** Past this fraction the episode counts as finished, not in progress. */
        private const val WATCHED_THRESHOLD = 0.95f

        private val SEASON_EPISODE =
            Regex("""S(\d{1,2})\s?E(\d{1,3})""", RegexOption.IGNORE_CASE)
    }
}
