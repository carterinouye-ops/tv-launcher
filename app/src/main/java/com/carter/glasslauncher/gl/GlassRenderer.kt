package com.carter.glasslauncher.gl

import com.carter.glasslauncher.util.ClockDistanceField
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import android.util.Log
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min
import java.io.File
import kotlin.math.floor
import kotlin.math.ceil

/** A glass panel's live geometry, handed to the shader every frame it moves. */
data class GlassPanel(
    var left: Float = 0f,
    var top: Float = 0f,
    var right: Float = 0f,
    var bottom: Float = 0f,
    var cornerRadius: Float = 0f,
    /** 0 = the shared thick-edged recipe, 1 = the flattened centre card. */
    var flatness: Float = 0f,

    /**
     * A damped copy of this panel's own rectangle, lagging behind while it resizes. The
     * shader folds the two together with a smooth minimum, so instead of a box changing
     * size the silhouette stretches and flows to catch up with itself -- surface tension,
     * near enough. When nothing is moving the two coincide and the blend is a no-op.
     */
    var trailLeft: Float = 0f,
    var trailTop: Float = 0f,
    var trailRight: Float = 0f,
    var trailBottom: Float = 0f,
    /** Smoothing radius in px for that union. 0 disables it. */
    var flow: Float = 0f,

    /**
     * 0 draws a rounded rectangle; 1 takes the panel's silhouette from the mask texture
     * instead, which is how the clock becomes glass numerals with no box around them.
     * Values between morph one into the other.
     */
    var maskAmount: Float = 0f,
    var inputProgress: Float = 0f,
    var inputOffsetY: Float = 0f,
    var widgetTransfer: Float = -1f,
    var clockTransfer: Float = -1f,
    /** Live music shapes bypass the stationary backdrop cache without changing material. */
    var dynamic: Boolean = false,
    var musicHost: Boolean = false,
    var musicX: Float = 0f,
    var musicY: Float = 0f,
    var musicHalfWidth: Float = 0f,
    var musicHalfHeight: Float = 0f,
    var musicJoin: Float = 0f,
    /** Two more drops [x, y, rx, ry] joined to the host the same way; rx 0 disables one. */
    val musicExtra: FloatArray = FloatArray(8),
    /** GL-only spring on the right edge (px), as the pill recoils after letting go. */
    var recoilRight: Float = 0f,
    var opacity: Float = 1f
)

/** One immutable UI-to-GL handoff prevents partially updated music geometry. */
data class MusicGlassFrame(
    val connected: Boolean = false, val x: Float = 0f, val y: Float = 0f,
    val rx: Float = 0f, val ry: Float = 0f, val join: Float = 0f, val free: Boolean = false, val phase: Float = 0f,
    /** Pill-end compression while the Home bead's neck is loaded (same scale as the paused ball's). */
    val squish: Float = 0f
)

data class MusicWaveFrame(val energy: Float = 0f, val time: Float = 0f,
    val color: Int = 0, val amount: Float = 0f, val secondary: Int = 0, val bass: Float = 0f,
    val vocalPulse: Float = 0f, val bassPulse: Float = 0f,
    val tertiary: Int = 0, val highs: Float = 0f, val highPulse: Float = 0f,
    /** Pause settles the folds to a flat light without fading their artwork colors. */
    val motion: Float = 1f)

/** Immutable geometry for the clock-to-player handoff, in root pixels. */
data class MusicPlayerFrame(val progress: Float = 0f,
    val left: Float = 0f, val top: Float = 0f, val right: Float = 0f, val bottom: Float = 0f,
    val expandedLeft: Float = 0f, val expandedTop: Float = 0f,
    val expandedRight: Float = 0f, val expandedBottom: Float = 0f, val seed: Float = 0f,
    /** Bottom of the expanded card's control section, where the wave lives; 0 = whole card. */
    val waveBottom: Float = 0f,
    /** Four immutable measured button rectangles, in root pixels. */
    val controlRects: FloatArray? = null)

/** Home-dock origin and the eased swipe sample; speed is 0..1 of the swipe's peak. */
data class BrowseGlassFrame(val progress: Float, val left: Float, val top: Float,
    val right: Float, val bottom: Float, val speed: Float = 0f)

/**
 * Marks the player's transition lifetime for cache invalidation and diagnostics.
 * Visible progress is published with MusicPlayerFrame by the native UI animation.
 */
class PlayerTween(val from: Float, val to: Float, val started: Long, val duration: Long) {
    fun progressAt(now: Long): Float = from + (to - from) *
        ((now - started).toDouble() / duration.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)
}

/** Full-resolution glass with cached gradients and bounded draw regions. */
class GlassRenderer : GLSurfaceView.Renderer {
    val panels = Array(MAX_PANELS) { GlassPanel() }
    /** Development-only A/B: bit 0 specializes wave endpoints; bit 1 skips zero-strength sidebar slab math. */
    @Volatile var debugGpuVariant = 3
    /** On-driver comparison against shading the old, full moving-card wave region. */
    @Volatile var debugFullWaveRegion = false
    @Volatile var debugGeneralPlayerClock = false
    @Volatile var debugDisableAdaptiveContrast = false
    @Volatile var debugDisableSurfaceLight = false
    private var lastGpuVariant = -1
    private fun gpuVariant() = if (com.carter.glasslauncher.BuildConfig.DEBUG) debugGpuVariant else 3
    private fun settledWaveOptimized() = gpuVariant() and 1 != 0
    private fun slabOptimized() = gpuVariant() and 2 != 0
    /** Reference path for same-frame device instrumentation; no persistent product setting. */
    @Volatile var debugOriginalRendering = false
    @Volatile var debugOriginalResources = false
    private fun resourceOptimized() = !com.carter.glasslauncher.BuildConfig.DEBUG || !debugOriginalResources
    private var referenceLastFrame = false
    private fun optimized() = !com.carter.glasslauncher.BuildConfig.DEBUG || !debugOriginalRendering
    fun debugBackdropBytes(): Long = backdropSlots.count { it.framebuffer != 0 }.toLong() * surfaceWidth * surfaceHeight * 4
    fun debugClockBytes(): Long = clockSnapFramebuffers.count { it != 0 }.toLong() * clockSnapWidth * clockSnapHeight * 4
    @Volatile var musicPlayer = MusicPlayerFrame()
    @Volatile var playerTween: PlayerTween? = null
    private val canvasScratch = FloatArray(2)
    private val extraScratch = FloatArray(8)
    private var drawingPlayer = MusicPlayerFrame()
    private val playerControls = Array(4) { GlassPanel() }
    private var playerControlProgram: Program? = null
    private var playerControlTexture = 0
    private var playerControlFramebuffer = 0
    private var playerControlWidth = 0
    private var playerControlHeight = 0
    private val playerControlSavedCrop = FloatArray(4)
    fun debugPlayerControlBytes(): Long = playerControlWidth.toLong() * playerControlHeight * 4
    private fun isPlayerControl(panel: GlassPanel) = playerControls.any { it === panel }
    @Volatile var musicWave = MusicWaveFrame()
    private var drawingWave = MusicWaveFrame()
    @Volatile var musicFlight: MusicFlight? = null
    @Volatile var musicFrame = MusicGlassFrame()
    /** Light limit (root px) while no selector is travelling: the paused light stays ahead of the resting selector. */
    @Volatile var heldReveal = NO_REVEAL_LIMIT
    /** Seconds driving the paused ball's living light. */
    @Volatile var pausedLightTime = 0f
    private var drawingHomeSquish = 0f
    @Volatile var pausedMusic = PausedMusicFrame()
    private var drawingPausedMusic = PausedMusicFrame()
    @Volatile var musicNavigationExpansion = 0f
    private val navigationMotion = MusicNavigationMotion()
    @Volatile var panelCount = 0
    @Volatile var browseFrame: BrowseGlassFrame? = null
    private var drawingBrowse: BrowseGlassFrame? = null
    private var drawingMovingBrowse = false
    private val browseSheetBounds = FloatArray(5)
    // Development controls for on-device quality and full-resolution throughput comparisons.
    @Volatile var debugOriginalBrowse = false
    @Volatile var debugLegacyMotion = false
    @Volatile var debugNativeOffscreen = true
    @Volatile var debugMotionWidth = 1152
    @Volatile var debugFixedMotion = false
    private var browseCoreProgram: Program? = null
    private var sidebarCoreProgram: Program? = null
    private var browseProgram: Program? = null
    private var browseSidebarProgram: Program? = null
    /**
     * Home glass is reshaping (the clock making room for the continue card). Moving panels are
     * drawn live over the cached backdrop instead of rebaking the whole backdrop every frame.
     */
    @Volatile var homeMotion = false
    /**
     * How far the clock has made room for the continue card: 0 at rest, 1 scaled by
     * [clockRoomScale] about its centre and moved by [clockRoomLift] window px. The UI applies
     * the same transform to the clock view. Movement shades live; a full-resolution cached
     * image is retained only for the resting pose currently on screen.
     */
    @Volatile var clockRoom = 0f
    @Volatile var clockRoomScale = 1f
    @Volatile var clockRoomLift = 0f
    private var rasterOriginX = 0f
    /** Offscreen target for a single morphing panel drawn below native resolution. */
    private var reducedFramebuffer = 0
    private var reducedTexture = 0
    private var reducedWidth = 0
    private var reducedHeight = 0
    private var rasterOriginY = 0f
    private val clockSnapFramebuffers = IntArray(2)
    private val clockSnapTextures = IntArray(2)
    private var clockSnapWidth = 0
    private var clockSnapHeight = 0
    /** Window-px region both snapshots cover, and what they were rendered from. */
    private val clockSnapRegion = FloatArray(4)
    private var clockSnapPose = -2
    private var clockSnapValid = false
    private var clockSnapMask: ClockDistanceField.Field? = null
    private val clockSnapInputs = FloatArray(10)
    private val clockSnapIds = IntArray(4)
    private val clockRest = FloatArray(8)
    private val publishedClockRest = FloatArray(8)

    /** The clock's untransformed card and glyph rects (window px), from the UI's layout. */
    fun setClockRest(rest: FloatArray) = synchronized(publishedClockRest) { rest.copyInto(publishedClockRest) }
    private val clockPose = FloatArray(8)
    /** The dock hosting a bead in its own surface: the continue card pulling out of it. */
    private var dockDropProgram: Program? = null
    /** How far home has swiped up this frame (window px); applied while drawing its panels. */
    private var homeShift = 0f
    @Volatile var displayDensity = 2f
    @Volatile var windowWidth = 0
    @Volatile var windowHeight = 0
    @Volatile var maskLeft = 0f
    @Volatile var maskTop = 0f
    @Volatile var maskRight = 0f
    @Volatile var maskBottom = 0f
    /** One-shot development export of the exact text-free material, with genuine alpha. */
    @Volatile var exportPanelDirectory: File? = null
    private val fallbackGroups = floatArrayOf(0.08f, 0.38f, 0.48f, 0.92f)
    private val fallbackInkBounds = floatArrayOf(0f, 0f, 1f, 1f)
    private val fallbackAnchors = floatArrayOf(0.23f, 0.58f, 0.43f, 0.58f, 0.70f, 0.58f)

    private data class Wallpaper(val sharp: Bitmap, val blurred: Bitmap, val canyonGlass: Boolean,
        val environment: GlassEnvironment)
    private data class PanelAssets(val nav: Bitmap, val dock: Bitmap)
    private val pendingPanelAssets = AtomicReference<PanelAssets?>()
    private var currentPanelAssets: PanelAssets? = null
    private var navAssetTexture = 0
    private var dockAssetTexture = 0
    private var assetProgram: Program? = null
    private var exportingPanels = false
    private var loggedAssets = 0
    private val pendingWallpaper = AtomicReference<Wallpaper?>()
    private val pendingMask = AtomicReference<ClockDistanceField.Field?>()
    // Keep the latest source textures available if Android recreates the GL context.
    private var currentWallpaper: Wallpaper? = null
    private var currentMask: ClockDistanceField.Field? = null

    private var wallpaperProgram: Program? = null
    private var glassProgram: Program? = null
    /** The continue card's glass: the standard lens plus the same slab bend as the browser sheet. */
    private var continueProgram: Program? = null
    /** Native wallpaper with the swipe's motion-resolution glass layer composited over it. */
    private var swipeCompositeProgram: Program? = null
    private var plainClockProgram: Program? = null
    private var fixedPanelProgram: Program? = null
    private var inputGlassProgram: Program? = null
    private var widgetProgram: Program? = null
    private var combinedProgram: Program? = null
    private var clockProgram: Program? = null
    private var musicProgram: Program? = null
    private var musicBeadProgram: Program? = null
    private var cachedPlayerProgram: Program? = null
    private var cachedPlayerJoinProgram: Program? = null
    private var cachedPlayerClockProgram: Program? = null
    private var cachedPlayerClockFastProgram: Program? = null
    private val clockState = ClockWidgetState()
    private val clockFlow = InputGlassState()
    private var previousClockTransfer = -1f
    private val inputState = InputGlassState()
    private var previousInputProgress = 0f
    private val widgetState = InputWidgetState()
    private var previousWidgetTransfer = -1f
    private var sharpTexture = 0
    private var blurTexture = 0
    private var maskTexture = 0
    private var maskTextureWidth = 0
    private var maskTextureHeight = 0
    private var normalsTexture = 0
    private var opticsTexture = 0
    private var surfaceWidth = 1
    private var surfaceHeight = 1
    private var textureWidth = 1
    private var textureHeight = 1
    /**
     * Cached composites of the wallpaper and every static panel at native resolution, one per
     * resting layout (home including its live card, and the open browser). Every moving liquid shape is
     * drawn above them. Returning to a layout that is already cached swaps slots instead of
     * re-shading its glass, which cost the browser sheet two or three frames each time.
     */
    private class BackdropSlot {
        var framebuffer = 0
        var texture = 0
        val geometry = FloatArray(MAX_PANELS * GEOMETRY_STRIDE)
        var liveMask = -1
        var textureGeneration = -1
        var maskGeneration = -1
        var lastUse = 0L
    }
    private val backdropSlots = Array(BACKDROP_SLOTS) { BackdropSlot() }
    private var backdropSlot = 0
    private val backdropFramebuffer: Int get() = backdropSlots[backdropSlot].framebuffer
    private var backdropUsable = true
    private var browsedLastFrame = false
    private val repaintHistory = Array(REPAINT_HISTORY) { FloatArray(4) { Float.NaN } }
    private var repaintFrame = 0
    private val repaintRect = IntArray(4)
    private var repaintPartial = false
    private var repaintSlot = -1
    private var repaintMask = -1
    private var repaintTextures = -1
    private var repaintWidth = 0
    private var repaintHeight = 0
    private val panelSignatures = Array(MAX_PANELS) { FloatArray(SIGNATURE_SIZE) { Float.NaN } }
    private val scratchSignature = FloatArray(SIGNATURE_SIZE)
    private val panelLastBounds = Array(MAX_PANELS) { FloatArray(4) }
    private val panelBoundsScratch = FloatArray(4)
    private val ageQuery = IntArray(1)
    private var backdropUses = 0L
    /** Bumped by wallpaper/asset uploads, and by each new clock mask, to retire stale slots. */
    private var textureGeneration = 0
    private var maskGeneration = 0
    /** The layout this frame wants cached: live-panel bits and every static panel's shape. */
    private var liveMask = 0
    // Preallocated half-resolution glass motion target; native UI stays full resolution.
    private var browseFramebuffer = 0
    private var browseTexture = 0
    private var browseWidth = 0
    private var browseHeight = 0
    private var rasterX = 1f
    private var rasterY = 1f
    private var glThreadPriority = android.os.Process.THREAD_PRIORITY_DEFAULT
    private var browserPriorityActive = false
    /** Debug GPU timing (`adb shell setprop log.tag.GlassGpu DEBUG`): one timer query per frame. */
    private val gpuQueries = IntArray(GPU_FRAMES * GPU_MARKS)
    private val gpuMarkNames = arrayOfNulls<String>(GPU_FRAMES * GPU_MARKS)
    private val gpuMarkCounts = IntArray(GPU_FRAMES)

    private val gpuQueryModes = arrayOfNulls<String>(GPU_FRAMES)
    private var gpuQueryFrame = 0
    private var gpuTiming = false
    private var gpuTimingCheckedAt = 0L
    private var gpuTimerSupported = false
    private var gpuTimerWarned = false
    private val gpuTimerResult = IntArray(1)
    private var frameMode = ""
    /** Reduced-resolution music wave, rendered once per frame while the player animates or is open. */
    // Two wave targets: a cheap one for the open/close animation and a sharp one for the
    // resting player, whose strip is small enough to shade at higher resolution.
    private val waveFramebuffers = IntArray(2)
    private val waveTextures = IntArray(2)
    private val waveTexWidths = IntArray(2)
    private val waveTexHeights = IntArray(2)
    private val waveOrigins = Array(2) { IntArray(2) }
    private val waveUv = floatArrayOf(1f, 1f, 0f, 0f)
    fun debugWaveBytes(): Long = waveTextures.indices.sumOf { if (waveTextures[it] != 0) waveTexWidths[it].toLong() * waveTexHeights[it] * 8 else 0L }
    private val waveScissors = Array(2) { IntArray(4) }
    private var waveProgram: Program? = null
    private var settledWaveProgram: Program? = null
    private var compactWaveProgram: Program? = null
    private var waveTexReady = false
    private var backdropWidth = 0
    private var backdropHeight = 0
    private val staticGeometry = FloatArray(MAX_PANELS * GEOMETRY_STRIDE)
    private val framebufferId = IntArray(1)
    private val crop = FloatArray(4)
    private val environmentCrop = FloatArray(4)
    private val environmentColors = FloatArray(12) { 1f }
    private val environmentAccents = FloatArray(12) { 1f }
    private val environmentLighting = FloatArray(9)
    private val vertices = FloatArray(8)
    private val textureId = IntArray(1)
    private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    // Uniform/attribute locations belong to a linked program, so resolve them once.
    private inner class Program(fragment: String) {
        private val candidate: LinkedProgram
        private val reference: LinkedProgram
        private val hasSurfaceLight = fragment.contains("uniform float uSurfaceOptics, uShoulderLimit;")
        // Driver comparisons compile on demand; normal drawing has no runtime
        // material switch or old/new lighting branches in the fragment shader.
        private val surfaceReference by lazy {
            LinkedProgram(efficientSlabSource(surfaceSource(fragment, false)))
        }
        init {
            val litFragment = surfaceSource(fragment, true)
            val source = efficientSlabSource(litFragment)
            candidate = LinkedProgram(source)
            reference = if (com.carter.glasslauncher.BuildConfig.DEBUG && source != litFragment) LinkedProgram(litFragment) else candidate
        }
        private fun surfaceSource(source: String, enabled: Boolean): String {
            var result = source.replace("uniform float uSurfaceOptics, uShoulderLimit;", "uniform float uShoulderLimit;")
                .replace("uSurfaceOptics", if (enabled) "1.0" else "0.0")
            if (!enabled) result = result.replace(
                "vec3 reflectedLight = uEnvironment[0] + normal.x * uEnvironment[1] + normal.y * uEnvironment[2];",
                "vec3 reflectedLight = vec3(1.0);")
            return result
        }
        private val active get() = if (debugDisableSurfaceLight && hasSurfaceLight) surfaceReference
            else if (slabOptimized()) candidate else reference
        val id get() = active.id
        val position get() = active.position
        fun u(name: String) = active.u(name)
        fun use() = active.use()
    }

    private class LinkedProgram(fragment: String) {
        val id = GlShader.buildProgram(VERTEX_SRC, fragment)
        val position = if (id != 0) GLES20.glGetAttribLocation(id, "aPosition") else -1
        private val locations = HashMap<String, Int>()
        fun u(name: String): Int = locations.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }
        fun use() = GLES20.glUseProgram(id)
        init {
            if (id != 0) {
                use()
                arrayOf("uSharp", "uBlur", "uMask", "uNormals").forEachIndexed { unit, name ->
                    GLES20.glUniform1i(u(name), unit)
                }
                GLES20.glUniform1i(u("uWaveTex"), WAVE_UNIT)
                GLES20.glUniform1i(u("uOptics"), 6)
            }
        }
    }

    fun setPanelAssets(nav: Bitmap, dock: Bitmap) {
        pendingPanelAssets.getAndSet(PanelAssets(nav, dock))?.let { it.nav.recycle(); it.dock.recycle() }
    }

    fun setWallpaper(sharp: Bitmap, blurred: Bitmap, canyonGlass: Boolean = false) {
        pendingWallpaper.set(Wallpaper(sharp, blurred, canyonGlass, GlassEnvironment(blurred, sharp)))
    }

    fun setMask(field: ClockDistanceField.Field) {
        pendingMask.set(field)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val shaderStart=android.os.SystemClock.elapsedRealtime()
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_STENCIL_TEST)
        sharpTexture = 0; blurTexture = 0; maskTexture = 0; normalsTexture = 0
        GLES20.glGenTextures(1, textureId, 0)
        opticsTexture = textureId[0]
        bindTexture(6, opticsTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, GlassOptics.SIZE, 1, 0,
            GLES20.GL_RGBA, GLES20.GL_FLOAT, GlassOptics.table())
        maskTextureWidth = 0; maskTextureHeight = 0
        backdropSlots.forEach { it.framebuffer = 0; it.texture = 0; it.textureGeneration = -1; it.lastUse = 0L }
        backdropSlot = 0; backdropUsable = true; textureGeneration++
        browseFramebuffer = 0; browseTexture = 0
        clockSnapFramebuffers.fill(0); clockSnapTextures.fill(0)
        clockSnapWidth = 0; clockSnapHeight = 0; clockSnapValid = false; clockSnapMask = null; clockSnapPose = -2
        reducedFramebuffer = 0; reducedTexture = 0; reducedWidth = 0; reducedHeight = 0
        repaintHistory.forEach { it[0] = Float.NaN }; repaintPartial = false; repaintSlot = -1
        gpuQueries.fill(0); gpuQueryModes.fill(null); gpuMarkCounts.fill(0); gpuTiming = false; gpuTimingCheckedAt = 0L
        gpuQueryFrame = 0; gpuTimerWarned = false; lastGpuVariant = -1
        gpuTimerSupported = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
            .split(' ').contains("GL_EXT_disjoint_timer_query")
        if (gpuTimerSupported) {
            GLES30.glGetQueryiv(GL_TIME_ELAPSED_EXT, GL_QUERY_COUNTER_BITS_EXT, gpuTimerResult, 0)
            gpuTimerSupported = gpuTimerResult[0] >= 30
        }
        browseWidth = 0; browseHeight = 0; rasterX = 1f; rasterY = 1f
        backdropWidth = 0; backdropHeight = 0
        playerControlTexture=0;playerControlFramebuffer=0;playerControlWidth=0;playerControlHeight=0
        waveFramebuffers.fill(0); waveTextures.fill(0); waveTexWidths.fill(0); waveTexHeights.fill(0)
        wallpaperProgram = Program(WALLPAPER_FRAGMENT_SRC)
        waveProgram = Program(waveFragment())
        // At rest uPlayerMaterial is exactly 1; compile out only the unused compact form.
        settledWaveProgram = Program(waveFragment()
            .replace("uniform float uPlayerMaterial;", "").replace("uPlayerMaterial", "1.0"))
        compactWaveProgram = Program(waveFragment()
            .replace("uniform float uPlayerMaterial;", "").replace("uPlayerMaterial", "0.0"))
        val standard = standardFragment()
        glassProgram = Program(standard)
        fixedPanelProgram = Program(fixedPanelFragment(standard))
        inputGlassProgram = Program(trimOutsideContour(standard))
        continueProgram = Program(withSlab(standard))
        plainClockProgram = Program(trimOutsideContour(withoutWave(standard)))
        // This texture already includes the player's lighting and exposure.
        var controlSource = withoutWave(standardFragment())
            // The control capture already contains the adapted player background.
            .replace("uniform float uAdaptiveContrast;", "").replace("uAdaptiveContrast", "0.0")
        val controlShapeStart = controlSource.indexOf("vec3 evaluateSurface(")
        val controlShapeEnd = controlSource.indexOf("void main()", controlShapeStart)
        controlSource = controlSource.replaceRange(controlShapeStart, controlShapeEnd, """
vec3 evaluateSurface(vec2 p) {
    return circleSurface(p - 0.5 * (uRect.xy + uRect.zw),
        0.5 * min(uRect.z - uRect.x, uRect.w - uRect.y));
}
""")
        val shadeStart = controlSource.indexOf("    float shade = mix(screenShade(")
        val shadeEnd = controlSource.indexOf(';', shadeStart)
        playerControlProgram = Program(controlSource.replaceRange(shadeStart,shadeEnd+1,"    float shade = 1.0;"))
        browseCoreProgram = Program(browseCoreFragment(false))
        sidebarCoreProgram = Program(browseCoreFragment(true))
        browseProgram = Program(browseFragment())
        browseSidebarProgram = Program(browseFragment(sidebar = true))
        // Same smooth union as the music pill, joined across the dock's top edge instead of
        // the nav's right end, so the bead is one glass surface with the dock until it pinches off.
        dockDropProgram = Program(withoutWave(musicFragment())
            .replace("smoothstep(uRect.z - 12.0 * uDriftScale, uRect.z + 12.0 * uDriftScale, px.x)",
                "1.0 - smoothstep(uRect.y - 12.0 * uDriftScale, uRect.y + 12.0 * uDriftScale, px.y)")
            .replace("(1.0 - beadOptics * (1.0 - uPlayerJoin))", "1.0"))
        widgetProgram = Program(widgetFragment())
        combinedProgram = Program(GLASS_FRAGMENT_SRC)
        val clockWidget = trimOutsideContour(clockWidgetFragment())
        clockProgram = Program(withoutWave(clockWidget))
        musicProgram = Program(musicFragment())
        musicBeadProgram = Program(withoutWave(musicBeadFragment()))
        cachedPlayerProgram = Program(cachedWave(standardFragment()
            .replace("uShape.y", "0.0").replace("uniform float uClockMaterial;", "").replace("uClockMaterial", "1.0")))
        cachedPlayerJoinProgram = Program(cachedWave(musicFragment()))
        // The forming canvas samples the very same light as the pill until they join.
        cachedPlayerClockProgram = Program(cachedWave(clockWidget
            .replace("uniform float uClockMaterial;", "").replace("uClockMaterial", "1.0")))
        // This canvas is always a box with the panel material. Remove the clock's
        // unused ellipse and material gates before the driver compiles it.
        cachedPlayerClockFastProgram = Program(cachedWave(clockWidget
            .replace("vec3 pool = mix(ellipse, box, max(smoothstep(0.56, 1.0, uClockProgress), uClockPoolBox));", "vec3 pool = box;")
            .replace("uniform float uClockPoolBox;", "").replace("uClockPoolBox", "1.0")
            .replace("uShape.y", "1.0")
            .replace("float clockMaterial = max(clock, uClockMaterial);", "float clockMaterial = 1.0;")
            .replace("float gentleBody = max(card, uClockMaterial);", "float gentleBody = 1.0;")
            .replace("uniform float uClockMaterial;", "").replace("uClockMaterial", "1.0")))
        assetProgram = Program(ASSET_FRAGMENT_SRC)
        swipeCompositeProgram = Program(SWIPE_COMPOSITE_FRAGMENT_SRC)
        navAssetTexture = 0; dockAssetTexture = 0; loggedAssets = 0
        Log.i("GlassSurface","Shader setup ${android.os.SystemClock.elapsedRealtime()-shaderStart}ms")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        val nextWidth = max(1, width); val nextHeight = max(1, height)
        val resized = surfaceWidth != nextWidth || surfaceHeight != nextHeight
        surfaceWidth = nextWidth; surfaceHeight = nextHeight
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        // A new window surface does not imply lost textures in the retained EGL context.
        if (resized) { releaseBackdrops(); releaseClockSnapshots(); releaseReducedTarget() }
        if (resized || browseFramebuffer == 0) prepareBrowseTarget()
        Log.i("GlassSurface", "buffer=${surfaceWidth}x${surfaceHeight} renderer=${GLES20.glGetString(GLES20.GL_RENDERER)}")
    }

    override fun onDrawFrame(gl: GL10?) {
        // This transition moves native cards too. Use the same published sample so
        // a late UI frame cannot leave the icons behind an independently moving sheet.
        val reference = !optimized() || !resourceOptimized() || (com.carter.glasslauncher.BuildConfig.DEBUG && debugOriginalBrowse)
        val variant = gpuVariant()
        if (reference != referenceLastFrame || variant != lastGpuVariant) {
            releaseBackdrops(); releaseClockSnapshots(); releaseWaves()
            referenceLastFrame = reference; lastGpuVariant = variant
        }
        val targetWidth = min(surfaceWidth, if (com.carter.glasslauncher.BuildConfig.DEBUG) (if (debugLegacyMotion) 960 else debugMotionWidth) else MOTION_WIDTH)
        if (browseWidth != targetWidth) prepareBrowseTarget()
        drawingBrowse = browseFrame
        val browserActive = drawingBrowse != null
        if (browserActive != browserPriorityActive) {
            if (browserActive) glThreadPriority = android.os.Process.getThreadPriority(android.os.Process.myTid())
            android.os.Process.setThreadPriority(if (browserActive)
                android.os.Process.THREAD_PRIORITY_DISPLAY else glThreadPriority)
            browserPriorityActive = browserActive
        }
        beginGpuTimer()
        // Consume the same published pose as the native artwork and controls. Advancing
        // the glass on a separate clock could cross the pill/card handoff while the UI
        // was still displaying an earlier frame, then visibly snap back when it caught up.
        drawingPlayer = musicPlayer
        drawingWave = musicWave
        drawingPausedMusic = pausedMusic
        updateWaveColorAnchors()
        uploadPendingTextures()
        val flight = musicFlight
        val motion = flight?.path?.frame(flight.progressAt(System.nanoTime()), returning = flight.to < flight.from) ?: musicFrame
        // The music light fills in behind the departing selector (root px; open = no limit).
        // The music light exists only on the wall side of the travelling selector: it
        // fills in behind it on the way out and is pushed ahead of it on the way back.
        waveReveal = if (motion.phase > 0f && motion.phase < 1f) motion.x - motion.rx * .3f else heldReveal
        panels[0].apply {
            // The pill end's hold and recoil are a shader deformation (uHomeSquish) now.
            recoilRight = 0f
            musicHost = motion.connected
            musicX = motion.x; musicY = motion.y
            musicHalfWidth = motion.rx; musicHalfHeight = motion.ry; musicJoin = motion.join
            musicExtra.fill(0f)
        }
        drawingHomeSquish = if (motion.connected) motion.squish else 0f
        panels[3].apply {
            val spread = if (motion.free && drawingPlayer.progress <= 0f) musicNavigationExpansion else 0f
            navigationMotion.update(spread)
            val homeX = motion.x + navigationMotion.x[0] * displayDensity
            left = if (motion.free) homeX - motion.rx * navigationMotion.rx[0] else 0f
            right = if (motion.free) homeX + motion.rx * navigationMotion.rx[0] else 0f
            top = if (motion.free) motion.y - motion.ry * navigationMotion.ry[0] else 0f
            bottom = if (motion.free) motion.y + motion.ry * navigationMotion.ry[0] else 0f
            cornerRadius = min(motion.rx * navigationMotion.rx[0], motion.ry * navigationMotion.ry[0])
            musicJoin = max(navigationMotion.join[0], navigationMotion.join[1]) * displayDensity
            musicExtra.fill(0f)
            if (spread > 0f) for (i in 1..2) {
                val o = (i - 1) * 4
                musicExtra[o] = motion.x + navigationMotion.x[i] * displayDensity
                musicExtra[o + 1] = motion.y
                musicExtra[o + 2] = motion.rx * navigationMotion.rx[i]
                musicExtra[o + 3] = motion.ry * navigationMotion.ry[i]
            }
        }
        val paused = drawingPausedMusic
        if (paused.visible && paused.connected && drawingPlayer.progress <= 0f) panels[0].apply {
            if (musicHost) {
                musicExtra[0]=paused.x; musicExtra[1]=paused.y
                musicExtra[2]=paused.rx; musicExtra[3]=paused.ry
                musicJoin=max(musicJoin,paused.join)
            } else {
                musicHost=true; musicX=paused.x; musicY=paused.y
                musicHalfWidth=paused.rx; musicHalfHeight=paused.ry; musicJoin=paused.join
            }
        }
        panels[PAUSED_MUSIC_PANEL].apply {
            dynamic=true
            val shown=paused.visible && !paused.connected && drawingPlayer.progress<=0f
            left=if(shown)paused.x-paused.rx else 0f; right=if(shown)paused.x+paused.rx else 0f
            top=if(shown)paused.y-paused.ry else 0f; bottom=if(shown)paused.y+paused.ry else 0f
            cornerRadius=min(paused.rx,paused.ry)
            musicExtra.fill(0f);musicJoin=0f
        }
        val player = drawingPlayer
        val playerT = player.progress
        panels[1].dynamic = playerT > 0f
        if (player.right > player.left) {
            // Two beats: the clock collapses in and blooms into the large player's glass
            // canvas just below the pill; the pill then reaches down to it and the two
            // become one card whose top is the pill (the clock half is drawn in drawPanel).
            val d = displayDensity
            val seed = player.seed * 6.2831855f
            val fall = ((playerT - PILL_FALL) / (PILL_LAND - PILL_FALL)).coerceIn(0f, 1f)
            panels[0].apply {
                if (playerT < PILL_LAND) {
                    // Dropping: the pill's underside sags toward the canvas, gravity-eased.
                    val sag = CANVAS_GAP * d * LiquidMotion.smooth(0f, 1f, fall)
                    val pinch = kotlin.math.sin(fall * Math.PI).toFloat() * 4f * d
                    left = player.left + pinch * .5f
                    right = player.right - pinch * .5f
                    top = player.top
                    bottom = player.bottom + sag
                    val join = playerJoin(playerT)
                    val pillRadius = (player.bottom - player.top) * .5f
                    cornerRadius = min((bottom - top) * .5f,
                        pillRadius + (PLAYER_CORNER * d - pillRadius) * join)
                    // Apple-style spacing: within GLASS_SPACING of the canvas a neck reaches
                    // down to it, thickening as the gap closes, so they join before touching.
                    // Measure to the canvas as it is right now: it is still blooming out of
                    // the orb, so the two grow toward each other and meet as it forms.
                    val canvasTop = player.bottom + CANVAS_GAP * d
                    playerCanvasHalf(player, canvasScratch)
                    val gap = (canvasTop + player.expandedBottom) * .5f - canvasScratch[1] - bottom
                    val proximity = (1f - gap / (GLASS_SPACING * d)).coerceIn(0f, 1f)
                    if (fall > 0f && proximity > 0f) {
                        val bridge = proximity * proximity * (3f - 2f * proximity)
                        musicHost = true
                        musicX = (left + right) * .5f + kotlin.math.sin(seed).toFloat() * 6f * d
                        musicHalfWidth = (right - left) * .5f * (.12f + .30f * bridge)
                        musicHalfHeight = max(2f * d, (gap + 6f * d) * .5f * bridge)
                        musicY = bottom - 3f * d + musicHalfHeight
                        musicJoin = 16f * d
                    }
                } else {
                    // One gentle settling ripple with zero velocity at both ends.
                    // The old impact and second pop started with abrupt velocity changes.
                    val settle = ((playerT - PILL_LAND) / (1f - PILL_LAND)).coerceIn(0f, 1f)
                    val ripple = kotlin.math.sin(settle * Math.PI * 2.0).toFloat() *
                        LiquidMotion.pulse(settle) * (1f - settle)
                    val squash = ripple * 4f * d
                    left = player.expandedLeft - squash * .35f
                    right = player.expandedRight + squash * .35f
                    top = player.expandedTop + squash
                    bottom = player.expandedBottom
                    cornerRadius = PLAYER_CORNER * d
                }
            }
        }
        if (playerT > 0f) panels[3].apply { left = 0f; right = 0f; top = 0f; bottom = 0f }
        homeShift = 0f
        if (drawingBrowse == null && browsedLastFrame) {
            // The UI thread resets these as the browser closes, but a frame already in flight
            // could write the last swipe pose back afterwards and leave them live.
            panels[2].dynamic = false
            for (i in 4..5) panels[i].apply { left = 0f; top = 0f; right = 0f; bottom = 0f; dynamic = false }
        }
        browsedLastFrame = drawingBrowse != null
        drawingBrowse?.let { browse ->
            val p = browse.progress.coerceIn(0f, 1f)
            val d = displayDensity
            val h = windowHeight.toFloat()
            // Home and the sheet are one tall page swiping up together.
            homeShift = BrowseMotion.homeLift(p, h)
            panels[2].apply {
                left = browse.left; right = browse.right
                top = browse.top - homeShift; bottom = browse.bottom - homeShift
                // Keep the dock's resting radius through the page swipe.
                flow = 0f
                dynamic = p > 0f && p < 1f
                musicHost = false
            }
            panels[4].apply {
                BrowseMotion.sheet(p, browse.speed, d, windowWidth.toFloat(), h, browseSheetBounds)
                left=browseSheetBounds[0]; top=browseSheetBounds[1]
                right=browseSheetBounds[2]; bottom=browseSheetBounds[3]
                cornerRadius=browseSheetBounds[4]
                flow=0f; flatness=0f; dynamic=p>0f && p<1f
            }
            // The frostier service lens rides inside the sheet with the native list.
            val sheetY = BrowseMotion.sheetOffset(p, browse.speed, d, h)
            panels[5].apply {
                left=42f*d; right=196f*d
                top=44f*d+sheetY; bottom=h-44f*d+sheetY
                cornerRadius=20f*d; flow=0f; flatness=0f
                dynamic=p>0f && p<1f
            }
        }
        if (sharpTexture == 0) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            frameMode = "empty"; noteFullRepaint(); endGpuTimer()
            return
        }
        val scale = max(surfaceWidth.toFloat() / textureWidth, surfaceHeight.toFloat() / textureHeight)
        crop[0] = (surfaceWidth - textureWidth * scale) / 2f
        crop[1] = (surfaceHeight - textureHeight * scale) / 2f
        crop[2] = textureWidth * scale
        crop[3] = textureHeight * scale
        crop.copyInto(environmentCrop)
        // Browser panels are zeroed outside the browser, and empty panels draw nothing.
        val count = MAX_PANELS
        checkStaticGeometry()
        // Texture units are global GL state; bind once for the whole frame.
        bindTexture(0, sharpTexture)
        bindTexture(1, blurTexture)
        bindTexture(2, maskTexture)
        bindTexture(3, normalsTexture)
        bindTexture(6, opticsTexture)
        renderWaveTexture()
        val inputMotion=panels[1].inputProgress.let{it>0f && it<1f} ||
            panels[1].widgetTransfer.let{it>0f && it<1f}
        // The swipe's first frame (progress 0) moves too: baking it would shade the whole
        // off-screen sheet at native resolution just before the motion starts.
        // An input morph alone stays on the native cached path: only the morphing glass is
        // rendered at reduced resolution (drawPanelReduced), the rest of the screen stays native.
        val moving = (drawingBrowse?.progress?.let { it < 1f } == true ||
            (inputMotion && drawingBrowse != null)) && browseFramebuffer != 0
        drawingMovingBrowse = moving
        val bake = !moving && backdropUsable && !selectBackdrop()
        val canCache = backdropUsable
        if (moving || !backdropUsable) noteFullRepaint()
        frameMode = when {
            moving -> "moving"
            !canCache -> "direct"
            bake -> "rebake"
            else -> "cached"
        }
        if (moving && com.carter.glasslauncher.BuildConfig.DEBUG && !debugLegacyMotion && !debugNativeOffscreen) {
            // Native moving glass: no reduced-resolution target or upscaling copy.
            // Tell tiled GPUs the preceding buffer contents are not needed.
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glDisable(GLES20.GL_BLEND)
            drawWallpaper()
            GLES20.glEnable(GLES20.GL_BLEND)
            panelBlend()
            for (i in 0 until count) drawPanel(panels[i])
        } else if (moving) {
            frameMode = "moving${browseWidth}"
            // Render directly into the small target: copying the native backdrop
            // into it first would spend much of the bandwidth we just saved.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, browseFramebuffer)
            // The clock and dock overlap the incoming sheet early in the swipe.
            // Keep that expensive overlap at the established motion budget, then
            // spend the saved work on a sharper sheet once the clock has left.
            // Both viewports share one preallocated target; no mid-swipe allocation.
            val overlap = inputMotion || (drawingBrowse?.progress ?: 0f) < .65f
            val motionW = if (overlap && !(com.carter.glasslauncher.BuildConfig.DEBUG && debugFixedMotion)) min(MOTION_OVERLAP_WIDTH,browseWidth) else browseWidth
            val motionH = max(1, (surfaceHeight.toLong() * motionW / surfaceWidth).toInt())
            GLES20.glViewport(0, 0, motionW, motionH)
            rasterX=motionW.toFloat()/surfaceWidth; rasterY=motionH.toFloat()/surfaceHeight
            val sharpWallpaper = SHARP_SWIPE_WALLPAPER && swipeCompositeProgram?.id?.let { it != 0 } == true
            if (sharpWallpaper) {
                // Only the moving glass is drawn small, over a clear target, premultiplied like
                // the clock snapshots. The still wallpaper is drawn at native resolution below it.
                GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
                GLES20.glScissor(0, 0, motionW, motionH)
                GLES20.glClearColor(0f, 0f, 0f, 0f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA,
                    GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            } else {
                gpuMark("wall")
                GLES20.glDisable(GLES20.GL_BLEND)
                drawWallpaper()
                GLES20.glEnable(GLES20.GL_BLEND)
                panelBlend()
            }
            for (i in 0 until count) drawPanel(panels[i])
            gpuMark("upscale")
            if (sharpWallpaper) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
                rasterX=1f; rasterY=1f
                // One native pass: the wallpaper and the small glass layer over it, composited in
                // the shader rather than as two full-screen draws.
                GLES20.glDisable(GLES20.GL_BLEND)
                val program = swipeCompositeProgram!!
                program.use()
                bindTexture(4, browseTexture)
                GLES20.glUniform1i(program.u("uSharp"), 0)
                GLES20.glUniform1i(program.u("uGlass"), 4)
                GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
                GLES20.glUniform4fv(program.u("uCrop"), 1, crop, 0)
                GLES20.glUniform2f(program.u("uGlassScale"), motionW.toFloat() / browseWidth, motionH.toFloat() / browseHeight)
                bindQuad(program, -1f, -1f, 1f, 1f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glEnable(GLES20.GL_BLEND)
                panelBlend()
            } else {
                GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, browseFramebuffer)
                GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
                GLES30.glBlitFramebuffer(0, 0, motionW, motionH, 0, 0, surfaceWidth, surfaceHeight,
                    GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
                rasterX=1f; rasterY=1f
            }
        } else if (canCache) {
            if (bake) {
                gpuMark("bake")
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, backdropFramebuffer)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                drawWallpaper()
                GLES20.glEnable(GLES20.GL_BLEND)
                panelBlend()
                // Exactly the panels recorded in this slot's layout.
                for (i in 0 until count) if (staticGeometry[i * GEOMETRY_STRIDE + 2] > staticGeometry[i * GEOMETRY_STRIDE]) {
                    // The dock is baked plain; a bead in its surface is patched in per frame.
                    val p = panels[i]
                    val hosting = p === panels[2] && p.musicHost
                    if (hosting) p.musicHost = false
                    drawPanel(p)
                    if (hosting) p.musicHost = true
                }
                GLES20.glDisable(GLES20.GL_BLEND)
                recordBackdrop()
            }
            backdropSlots[backdropSlot].lastUse = ++backdropUses
            gpuMark("blit")
            // Repaint only what changed since this buffer was last shown (see planRepaint).
            val repaint = if (PARTIAL_REDRAW) planRepaint(full = bake || inputMotion) else REPAINT_FULL
            if (repaint == REPAINT_NONE) frameMode = "unchanged"
            else {
                if (repaint == REPAINT_PART) {
                    frameMode = "partial"
                    GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
                    GLES20.glScissor(repaintRect[0], repaintRect[1], repaintRect[2], repaintRect[3])
                }
                GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, backdropFramebuffer)
                GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
                GLES30.glBlitFramebuffer(0, 0, surfaceWidth, surfaceHeight,
                    0, 0, surfaceWidth, surfaceHeight, GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES20.glEnable(GLES20.GL_BLEND)
                panelBlend()
                for (i in 0 until count) if (isLivePanel(panels[i])) {
                    if (i == 1 && clockFromSnapshots(panels[i]) && drawClockFromSnapshots(panels[i])) continue
                    // The clock making room for the continue card is live glass too, and
                    // as large: shade that brief motion at the input morph's reduced scale.
                    if (i == 1 && inputMotion && drawPanelReduced(panels[i], INPUT_MOTION_SCALE)) continue
                    if (i == 1 && clockRoomMoving() && drawPanelReduced(panels[i], ROOM_MOTION_SCALE)) continue
                    drawPanel(panels[i])
                }
                if (panels[2].musicHost) drawDockBeadPatch(panels[2])
                if (repaint == REPAINT_PART) GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            }
        } else {
            // Retain a full-quality direct path if an off-screen target is unavailable.
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawWallpaper()
            GLES20.glEnable(GLES20.GL_BLEND)
            panelBlend()
            for (i in 0 until count) drawPanel(panels[i])
        }
        gpuMark("controls")
        drawPlayerControls()
        GLES20.glDisable(GLES20.GL_BLEND)
        endGpuTimer()
        // Scene compositing preserves the opaque wallpaper alpha, so the TV can
        // scan out RGBA directly without a second full-screen alpha-only clear.
        exportPanelDirectory?.takeIf { panels[0].right > panels[0].left &&
            panels[2].right > panels[2].left && !panels[0].musicHost }?.let { directory ->
            exportPanelDirectory = null
            runCatching { exportPanelPngs(directory) }
                .onSuccess { Log.i("GlassAssets", "Exported canyon nav and dock PNGs") }
                .onFailure { Log.e("GlassAssets", "PNG export failed", it) }
        }
    }

    private fun releasePlayerControls() {
        if (playerControlTexture != 0) {
            textureId[0]=playerControlTexture;GLES20.glDeleteTextures(1,textureId,0)
        }
        if (playerControlFramebuffer != 0) {
            framebufferId[0]=playerControlFramebuffer;GLES30.glDeleteFramebuffers(1,framebufferId,0)
        }
        playerControlTexture=0;playerControlFramebuffer=0;playerControlWidth=0;playerControlHeight=0
    }

    /** Small circular lenses refract the actual player/wave composite beneath them. */
    private fun drawPlayerControls() {
        val player=drawingPlayer
        if (player.progress <= 0f) { releasePlayerControls();return }
        val rects=player.controlRects ?: return
        if (rects.size != 16 || playerControlProgram?.id == 0) return
        val sx=surfaceWidth.toFloat()/max(1,windowWidth)
        val sy=surfaceHeight.toFloat()/max(1,windowHeight)
        val rise=(7f*displayDensity).toInt().toFloat()
        val guard=48f*sx
        // Bounds stay fixed throughout the fade/translation, so no frame reallocates.
        var left=Float.POSITIVE_INFINITY;var top=Float.POSITIVE_INFINITY
        var right=Float.NEGATIVE_INFINITY;var bottom=Float.NEGATIVE_INFINITY
        for (i in 0..3) {
            val at=i*4
            left=min(left,rects[at]*sx);top=min(top,rects[at+1]*sy)
            right=max(right,rects[at+2]*sx);bottom=max(bottom,(rects[at+3]+rise)*sy)
        }
        val l=floor(left-guard).toInt().coerceIn(0,surfaceWidth)
        val t=floor(top-guard).toInt().coerceIn(0,surfaceHeight)
        val r=ceil(right+guard).toInt().coerceIn(0,surfaceWidth)
        val b=ceil(bottom+guard).toInt().coerceIn(0,surfaceHeight)
        val w=r-l;val h=b-t
        if (w<=0 || h<=0) return
        if (playerControlTexture==0 || w!=playerControlWidth || h!=playerControlHeight) {
            releasePlayerControls()
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0+7)
            GLES20.glGenTextures(1,textureId,0);playerControlTexture=textureId[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,playerControlTexture)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D,0,GLES30.GL_RGBA8,w,h,0,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,null)
            GLES30.glGenFramebuffers(1,framebufferId,0);playerControlFramebuffer=framebufferId[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,playerControlFramebuffer)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER,GLES30.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,playerControlTexture,0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,0)
            playerControlWidth=w;playerControlHeight=h
        }
        val x=((player.progress-.60f)/(.82f-.60f)).coerceIn(0f,1f)
        val reveal=x*x*(3f-2f*x)
        if (reveal<=0f) return
        // Blit rather than glCopyTexSubImage2D: on Mali the copy from the window surface
        // intermittently returned stale pixels (an old pill frame) for ~20 s after opening.
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER,0)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER,playerControlFramebuffer)
        GLES30.glBlitFramebuffer(l,surfaceHeight-b,r,surfaceHeight-t,0,0,w,h,
            GLES30.GL_COLOR_BUFFER_BIT,GLES30.GL_NEAREST)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,0)
        crop.copyInto(playerControlSavedCrop)
        // A framebuffer copy is bottom-up; a negative crop height flips sampling once.
        crop[0]=l.toFloat();crop[1]=b.toFloat();crop[2]=w.toFloat();crop[3]=-h.toFloat()
        bindTexture(0,playerControlTexture);bindTexture(1,playerControlTexture)
        GLES20.glEnable(GLES20.GL_BLEND);panelBlend()
        try {
            for(i in 0..3) {
                val at=i*4;val panel=playerControls[i]
                panel.left=rects[at];panel.top=rects[at+1]+rise*(1f-reveal)
                panel.right=rects[at+2];panel.bottom=rects[at+3]+rise*(1f-reveal)
                panel.cornerRadius=min(panel.right-panel.left,panel.bottom-panel.top)*.5f
                panel.opacity=reveal
                drawPanelAt(panel)
            }
        } finally {
            playerControlSavedCrop.copyInto(crop)
            bindTexture(0,sharpTexture);bindTexture(1,blurTexture)
        }
    }

    private fun exportPanelPngs(directory: File) {
        exportingPanels = true
        directory.mkdirs()
        val framebuffer = IntArray(1)
        val texture = IntArray(1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + 7)
        GLES20.glGenTextures(1, texture, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, surfaceWidth, surfaceHeight,
            0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES30.glGenFramebuffers(1, framebuffer, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texture[0], 0)
        try {
            check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE)
            bindTexture(0, sharpTexture); bindTexture(1, blurTexture)
            bindTexture(2, maskTexture); bindTexture(3, normalsTexture)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA,
                GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            val sx = surfaceWidth.toFloat() / max(1, windowWidth)
            val sy = surfaceHeight.toFloat() / max(1, windowHeight)
            listOf(0 to "canyon-glass-nav.png", 2 to "canyon-glass-dock.png").forEach { (index, name) ->
                val panel = panels[index]
                GLES20.glClearColor(0f, 0f, 0f, 0f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                drawPanel(panel)
                val l = floor(panel.left * sx).toInt().coerceIn(0, surfaceWidth - 1)
                val t = floor(panel.top * sy).toInt().coerceIn(0, surfaceHeight - 1)
                val r = ceil(panel.right * sx).toInt().coerceIn(l + 1, surfaceWidth)
                val b = ceil(panel.bottom * sy).toInt().coerceIn(t + 1, surfaceHeight)
                val w = r - l; val h = b - t
                val pixels = ByteBuffer.allocateDirect(w * h * 4)
                GLES20.glReadPixels(l, surfaceHeight - b, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                val argb = IntArray(w * h)
                for (y in 0 until h) for (x in 0 until w) {
                    val offset = (y * w + x) * 4
                    val alpha = pixels.get(offset + 3).toInt() and 255
                    fun channel(i: Int): Int = if (alpha == 0) 0 else
                        (((pixels.get(offset + i).toInt() and 255) * 255 + alpha / 2) / alpha).coerceAtMost(255)
                    argb[(h - 1 - y) * w + x] = (alpha shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
                }
                val bitmap = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
                try { File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { bitmap.recycle() }
            }
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            exportingPanels = false
            GLES20.glDeleteFramebuffers(1, framebuffer, 0)
            GLES20.glDeleteTextures(1, texture, 0)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    private fun beginGpuTimer() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - gpuTimingCheckedAt > 1000) {
            gpuTimingCheckedAt = now
            val want = Log.isLoggable("GlassGpu", Log.DEBUG)
            if (want && !gpuTimerSupported && !gpuTimerWarned) {
                Log.w("GlassGpu", "GPU timer unsupported; no timing samples collected")
                gpuTimerWarned = true
            }
            if (want && gpuTimerSupported && gpuQueries[0] == 0) GLES30.glGenQueries(gpuQueries.size, gpuQueries, 0)
            gpuTiming = want && gpuTimerSupported && gpuQueries[0] != 0
        }
        if (!gpuTiming) return
        GLES20.glGetIntegerv(GL_GPU_DISJOINT_EXT, gpuTimerResult, 0)
        if (gpuTimerResult[0] != 0) {
            gpuQueryModes.fill(null)
            Log.d("GlassGpu", "Discarded pending timing samples: GPU disjoint")
        }
        // Read the frame whose queries we are about to reuse: issued GPU_FRAMES frames ago.
        val frame = gpuQueryFrame % GPU_FRAMES
        gpuQueryModes[frame]?.let { mode ->
            val result = gpuTimerResult
            var total = 0.0
            val passes = StringBuilder()
            for (m in 0 until gpuMarkCounts[frame]) {
                val q = gpuQueries[frame * GPU_MARKS + m]
                GLES30.glGetQueryObjectuiv(q, GLES30.GL_QUERY_RESULT_AVAILABLE, result, 0)
                if (result[0] == 0) { total = -1.0; break }
                GLES30.glGetQueryObjectuiv(q, GLES30.GL_QUERY_RESULT, result, 0)
                val raw = result[0].toLong() and 0xffffffffL
                val ms = raw / 1e6
                if (raw == 0xffffffffL || ms > 1000) { total = -1.0; break }
                total += ms
                passes.append(' ').append(gpuMarkNames[frame * GPU_MARKS + m]).append('=').append("%.2f".format(ms))
            }
            if (total >= 0) Log.d("GlassGpu", "%s %.2f%s".format(mode, total, passes))
            gpuQueryModes[frame] = null
        }
        gpuMarkCounts[frame] = 0
        gpuMark("setup")
    }

    /** A single frame query avoids counting the same tiled render pass under several marks. */
    private fun gpuMark(name: String) {
        if (!gpuTiming) return
        val frame = gpuQueryFrame % GPU_FRAMES
        if (gpuMarkCounts[frame] != 0) return
        gpuMarkNames[frame * GPU_MARKS] = if (name == "setup") "frame" else name
        GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, gpuQueries[frame * GPU_MARKS])
        gpuMarkCounts[frame] = 1
    }

    private fun endGpuTimer() {
        if (!gpuTiming) return
        val frame = gpuQueryFrame % GPU_FRAMES
        if (gpuMarkCounts[frame] in 1..GPU_MARKS) GLES30.glEndQuery(GL_TIME_ELAPSED_EXT)
        gpuMarkCounts[frame] = minOf(gpuMarkCounts[frame], GPU_MARKS)
        GLES20.glGetIntegerv(GL_GPU_DISJOINT_EXT, gpuTimerResult, 0)
        if (gpuTimerResult[0] != 0) {
            gpuQueryModes.fill(null)
            Log.d("GlassGpu", "Discarded pending timing samples: GPU disjoint")
        } else gpuQueryModes[frame] = frameMode
        gpuQueryFrame++
    }

    private fun isLivePanel(p: GlassPanel): Boolean =
        // Home geometry/fades move throughout the browser transition. Keep those
        // out of the static wallpaper cache without overriding their music state.
        (drawingBrowse?.progress?.let { it < 1f } == true &&
            (p === panels[0] || p === panels[1] || p === panels[3] || p === panels[PAUSED_MUSIC_PANEL])) ||
        // The card is small and moves often; baking each resting spot would evict whole layouts.
        (p === panels[CONTINUE_PANEL] && p.right > p.left) ||
        (p === panels[1] && clockRoomMoving()) || clockFromSnapshots(p) ||
        p.dynamic || (p.musicHost && p !== panels[2]) || p.flow > 0f ||
        p.inputProgress > 0f || p.widgetTransfer >= 0f || p.clockTransfer >= 0f ||
        (p.maskAmount > .001f && p.maskAmount < .999f)

    private fun checkStaticGeometry() {
        var mask = 0
        staticGeometry.fill(0f)
        for (i in 0 until MAX_PANELS) {
            val p = panels[i]
            if (isLivePanel(p)) { mask = mask or (1 shl i); continue }
            // Empty and off-screen panels draw nothing, whatever stale shape they still carry.
            val shift = if (i == 0 || i == 1 || i == 3 || i == PAUSED_MUSIC_PANEL) homeShift else 0f
            if (p.right <= p.left || p.bottom <= p.top || p.top - shift >= windowHeight || p.bottom - shift <= 0f) continue
            val o = i * GEOMETRY_STRIDE
            staticGeometry[o] = p.left; staticGeometry[o + 1] = p.top
            staticGeometry[o + 2] = p.right; staticGeometry[o + 3] = p.bottom
            staticGeometry[o + 4] = p.cornerRadius; staticGeometry[o + 5] = p.maskAmount
            staticGeometry[o + 6] = p.flatness
        }
        liveMask = mask
    }

    /** Whether [slot] already holds this frame's layout, baked from the current textures. */
    private fun holds(slot: BackdropSlot): Boolean = slot.framebuffer != 0 &&
        // Empty geometry already records exclusion of live/off-screen panels. Their
        // live bits do not change any cached pixel and must not duplicate a backdrop.
        slot.textureGeneration == textureGeneration &&
        // A slot that drew the clock itself is retired by the next minute's glyphs.
        (staticGeometry[GEOMETRY_STRIDE + 2] <= staticGeometry[GEOMETRY_STRIDE] || slot.maskGeneration == maskGeneration) &&
        slot.geometry.contentEquals(staticGeometry)

    /** Points the backdrop at a slot holding this layout; false when that slot must be baked. */
    private fun selectBackdrop(): Boolean {
        if (holds(backdropSlots[backdropSlot])) return true
        val hit = backdropSlots.indexOfFirst { holds(it) }
        if (hit >= 0) {
            if (gpuTiming) Log.d("GlassGpu", "backdrop: reuse slot $hit (live ${Integer.toBinaryString(liveMask)})")
            backdropSlot = hit
            return true
        }
        // Bake over the least recently shown layout so the others survive for the way back.
        var lru = 0
        for (i in backdropSlots.indices) if (backdropSlots[i].lastUse < backdropSlots[lru].lastUse) lru = i
        backdropSlot = lru
        backdropSlots[lru].textureGeneration = -1
        if (gpuTiming) {
            val near = backdropSlots.filter { it.liveMask == liveMask }.maxByOrNull { it.lastUse }
            val diff = near?.let { n -> (0 until MAX_PANELS).filter { i ->
                (0 until GEOMETRY_STRIDE).any { n.geometry[i * GEOMETRY_STRIDE + it] != staticGeometry[i * GEOMETRY_STRIDE + it] }
            }.joinToString { i -> "p$i " + (0 until GEOMETRY_STRIDE).joinToString(",") { "%.1f".format(staticGeometry[i * GEOMETRY_STRIDE + it]) } +
                " was " + (0 until GEOMETRY_STRIDE).joinToString(",") { "%.1f".format(n.geometry[i * GEOMETRY_STRIDE + it]) } } }
            Log.d("GlassGpu", "backdrop: bake slot $lru (live ${Integer.toBinaryString(liveMask)}) gen=${near?.textureGeneration}/${near?.maskGeneration} now=$textureGeneration/$maskGeneration browse=${drawingBrowse?.progress}/${drawingBrowse?.speed} $diff")
        }
        if (!allocateBackdrop(backdropSlots[lru])) backdropUsable = false
        return false
    }

    private fun recordBackdrop() {
        val slot = backdropSlots[backdropSlot]
        staticGeometry.copyInto(slot.geometry)
        slot.liveMask = liveMask
        slot.textureGeneration = textureGeneration
        slot.maskGeneration = maskGeneration
    }

    private fun allocateBackdrop(slot: BackdropSlot): Boolean {
        if (slot.framebuffer != 0 && backdropWidth == surfaceWidth && backdropHeight == surfaceHeight) return true
        if (backdropWidth != surfaceWidth || backdropHeight != surfaceHeight) releaseBackdrops()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + 7)
        GLES20.glGenTextures(1, textureId, 0)
        slot.texture = textureId[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slot.texture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            surfaceWidth, surfaceHeight, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES30.glGenFramebuffers(1, framebufferId, 0)
        slot.framebuffer = framebufferId[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, slot.framebuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, slot.texture, 0)
        val complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        backdropWidth = surfaceWidth; backdropHeight = surfaceHeight
        if (!complete) {
            Log.w("GlassSurface", "Native-resolution backdrop cache unavailable; using direct rendering")
            releaseBackdrops()
        }
        return complete
    }

    private fun releaseBackdrop(slot: BackdropSlot) {
        if (slot.framebuffer != 0) { framebufferId[0] = slot.framebuffer; GLES30.glDeleteFramebuffers(1, framebufferId, 0) }
        if (slot.texture != 0) { textureId[0] = slot.texture; GLES20.glDeleteTextures(1, textureId, 0) }
        slot.framebuffer = 0; slot.texture = 0; slot.textureGeneration = -1; slot.lastUse = 0L
    }

    private fun releaseBackdrops() {
        for (slot in backdropSlots) releaseBackdrop(slot)
    }

    /** Retire pixels that cannot be used again; never evict another valid resting layout. */
    private fun releaseStaleBackdrops() {
        for (slot in backdropSlots) {
            val bakedClock = slot.geometry[GEOMETRY_STRIDE + 2] > slot.geometry[GEOMETRY_STRIDE]
            if (slot.framebuffer != 0 && (slot.textureGeneration != textureGeneration ||
                    (bakedClock && slot.maskGeneration != maskGeneration))) releaseBackdrop(slot)
        }
    }

    /** GL thread only: keep Home ready, release screens that cannot be visible in another app. */
    fun trimForBackground() {
        // Surface destruction can race an Activity pause. Never forget live texture IDs
        // unless this thread can actually delete them in a current context.
        if (android.opengl.EGL14.eglGetCurrentContext() == android.opengl.EGL14.EGL_NO_CONTEXT) return
        releasePlayerControls()
        val keep = backdropSlots.filter { slot ->
            slot.framebuffer != 0 && slot.textureGeneration == textureGeneration &&
                slot.geometry[4 * GEOMETRY_STRIDE + 2] <= slot.geometry[4 * GEOMETRY_STRIDE] &&
                slot.geometry[5 * GEOMETRY_STRIDE + 2] <= slot.geometry[5 * GEOMETRY_STRIDE]
        }.maxByOrNull { it.lastUse }
        for (slot in backdropSlots) if (slot !== keep) releaseBackdrop(slot)
        releaseWaves()
        Log.d("LauncherResume", "Trimmed optional glass targets; Home retained=${keep != null}")
    }

    private fun releaseWaves() {
        for (i in waveTextures.indices) {
            if (waveFramebuffers[i] != 0) {
                framebufferId[0] = waveFramebuffers[i]; GLES30.glDeleteFramebuffers(1, framebufferId, 0)
            }
            if (waveTextures[i] != 0) {
                textureId[0] = waveTextures[i]; GLES20.glDeleteTextures(1, textureId, 0)
            }
        }
        waveFramebuffers.fill(0); waveTextures.fill(0)
        waveTexWidths.fill(0); waveTexHeights.fill(0); waveTexReady = false
    }

    private fun panelBlend() {
        // Main targets start with opaque wallpaper (or its cached composite).
        // RGB is unchanged; preserve alpha=1 instead of repairing it in another pass.
        // Transparent export/clock-snapshot targets set their own blend function.
        GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA,GLES20.GL_ONE_MINUS_SRC_ALPHA,
            GLES20.GL_ZERO,GLES20.GL_ONE)
    }

    private fun prepareBrowseTarget() {
        if (browseFramebuffer != 0) {
            framebufferId[0]=browseFramebuffer; GLES30.glDeleteFramebuffers(1,framebufferId,0)
            textureId[0]=browseTexture; GLES20.glDeleteTextures(1,textureId,0)
        }
        val motionWidth = if (com.carter.glasslauncher.BuildConfig.DEBUG) (if (debugLegacyMotion) 960 else debugMotionWidth) else MOTION_WIDTH
        val scale = min(1f, motionWidth.toFloat() / surfaceWidth)
        browseWidth=max(1,(surfaceWidth*scale).toInt())
        browseHeight=max(1,(surfaceHeight*scale).toInt())
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + 7)
        GLES20.glGenTextures(1,textureId,0); browseTexture=textureId[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,browseTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D,0,GLES30.GL_RGBA8,browseWidth,browseHeight,
            0,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,null)
        GLES30.glGenFramebuffers(1,framebufferId,0); browseFramebuffer=framebufferId[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,browseFramebuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER,GLES30.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,browseTexture,0)
        val complete=GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)==GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,0)
        if (!complete) {
            GLES30.glDeleteFramebuffers(1,framebufferId,0); GLES20.glDeleteTextures(1,textureId,0)
            browseFramebuffer=0; browseTexture=0
            Log.w("GlassSurface","Browser motion target unavailable; retaining native rendering")
        }
    }

    private fun drawWallpaper() {
        val program = wallpaperProgram ?: return
        if (program.id == 0) return
        program.use()
        bindQuad(program, -1f, -1f, 1f, 1f)
        GLES20.glUniform2f(program.u("uRasterScale"), rasterX, rasterY)
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES20.glUniform4fv(program.u("uCrop"), 1, crop, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Use the bundled, wallpaper-matched PNG at its native crop. Morphs still shade live. */
    /** Only the clock's actual shrink/lift needs live refraction, not the card's remaining motion. */
    private fun clockRoomMoving(): Boolean = homeMotion && clockRoom > 0f && clockRoom < 1f

    /** Resting poses reuse snapshots; movement shades the current glyph geometry every frame. */
    private fun clockFromSnapshots(p: GlassPanel): Boolean = p === panels[1] && drawingBrowse == null &&
        !clockRoomMoving() &&
        currentMask != null && assetProgram != null && p.maskAmount >= .999f && p.inputProgress <= 0f &&
        p.widgetTransfer < 0f && p.clockTransfer < 0f && p.flow <= 0f && drawingPlayer.progress <= 0f &&
        playerTween == null && publishedClockRest[2] > publishedClockRest[0]

    /**
     * Re-shades only the part of the dock around a bead it is hosting: wallpaper first so the
     * baked dock underneath is replaced rather than layered twice, then the joined glass.
     */
    private fun drawDockBeadPatch(dock: GlassPanel) {
        val sx = surfaceWidth.toFloat() / max(1, windowWidth); val sy = surfaceHeight.toFloat() / max(1, windowHeight)
        val reach = dock.musicJoin + 20f * displayDensity
        val l = ((dock.musicX - dock.musicHalfWidth - reach) * sx).coerceIn(0f, surfaceWidth.toFloat())
        val r = ((dock.musicX + dock.musicHalfWidth + reach) * sx).coerceIn(0f, surfaceWidth.toFloat())
        val t = ((dock.musicY - dock.musicHalfHeight - reach) * sy).coerceIn(0f, surfaceHeight.toFloat())
        // Deep enough into the body that the joined optics have blended back to the dock's.
        val b = ((max(dock.musicY + dock.musicHalfHeight, dock.top) + 40f * displayDensity) * sy)
            .coerceIn(0f, surfaceHeight.toFloat())
        if (r <= l || b <= t) return
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        var x0 = floor(l).toInt(); var y0 = floor(surfaceHeight - b).toInt()
        var x1 = x0 + ceil(r - l).toInt(); var y1 = y0 + ceil(b - t).toInt()
        if (repaintPartial) {
            x0 = max(x0, repaintRect[0]); y0 = max(y0, repaintRect[1])
            x1 = min(x1, repaintRect[0] + repaintRect[2]); y1 = min(y1, repaintRect[1] + repaintRect[3])
            if (x1 <= x0 || y1 <= y0) return
        }
        GLES20.glScissor(x0, y0, x1 - x0, y1 - y0)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawWallpaper()
        GLES20.glEnable(GLES20.GL_BLEND)
        panelBlend()
        drawPanel(dock)
        if (repaintPartial) GLES20.glScissor(repaintRect[0], repaintRect[1], repaintRect[2], repaintRect[3])
        else GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    /**
     * Partial redraw. The window buffer about to be drawn still holds the frame from
     * [bufferAge] swaps ago, so only what changed in those frames needs repainting: the
     * backdrop copy and the live glass are clipped to that rectangle, and an unchanged frame
     * draws nothing. Idle home with music used to re-copy the whole 1080p backdrop every frame
     * for a pill-sized change. Anything complex (morphs, player, rebakes, slot switches,
     * new clock glyphs, unknown buffer age) repaints the full frame.
     */
    private fun planRepaint(full: Boolean): Int {
        val sx = surfaceWidth.toFloat() / max(1, windowWidth); val sy = surfaceHeight.toFloat() / max(1, windowHeight)
        var whole = full || drawingPlayer.progress > 0f || playerTween != null ||
            backdropSlot != repaintSlot || maskGeneration != repaintMask || textureGeneration != repaintTextures ||
            surfaceWidth != repaintWidth || surfaceHeight != repaintHeight
        repaintSlot = backdropSlot; repaintMask = maskGeneration; repaintTextures = textureGeneration
        repaintWidth = surfaceWidth; repaintHeight = surfaceHeight
        // This frame's changes: every live panel whose state moved, old and new bounds.
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        val waving = drawingWave.amount > 0f
        for (i in 0 until MAX_PANELS) {
            val p = panels[i]
            val live = isLivePanel(p) || (i == 2 && p.musicHost)
            val sig = panelSignatures[i]
            val changed = panelSignature(p, i, live, scratchSignature) || (live && waving && (i == 0 || i == 3))
            scratchSignature.copyInto(sig)
            val now = panelBoundsScratch
            val bounded = !live || panelRepaintBounds(p, i, now)
            if (!bounded) whole = true
            if (changed) {
                val prev = panelLastBounds[i]
                if (prev[2] > prev[0]) { l = min(l, prev[0]); t = min(t, prev[1]); r = max(r, prev[2]); b = max(b, prev[3]) }
                if (live && bounded && now[2] > now[0]) { l = min(l, now[0]); t = min(t, now[1]); r = max(r, now[2]); b = max(b, now[3]) }
            }
            if (live && bounded) now.copyInto(panelLastBounds[i]) else panelLastBounds[i].fill(0f)
        }
        val slot = repaintHistory[repaintFrame % REPAINT_HISTORY]
        repaintFrame++
        if (whole) { slot[0] = Float.NaN; repaintPartial = false; return REPAINT_FULL }
        if (r > l) { slot[0] = l * sx; slot[1] = t * sy; slot[2] = r * sx; slot[3] = b * sy } else slot.fill(0f)
        // Everything changed since the buffer we are drawing into was last on screen.
        val age = bufferAge()
        if (age <= 0 || age > REPAINT_HISTORY) { repaintPartial = false; return REPAINT_FULL }
        var ul = Float.MAX_VALUE; var ut = Float.MAX_VALUE; var ur = -Float.MAX_VALUE; var ub = -Float.MAX_VALUE
        for (k in 0 until age) {
            val h = repaintHistory[((repaintFrame - 1 - k) % REPAINT_HISTORY + REPAINT_HISTORY) % REPAINT_HISTORY]
            if (h[0].isNaN()) { repaintPartial = false; return REPAINT_FULL }
            if (h[2] > h[0]) { ul = min(ul, h[0]); ut = min(ut, h[1]); ur = max(ur, h[2]); ub = max(ub, h[3]) }
        }
        if (ur <= ul) { repaintPartial = false; return REPAINT_NONE }
        val x0 = floor(ul).toInt().coerceIn(0, surfaceWidth); val x1 = ceil(ur).toInt().coerceIn(0, surfaceWidth)
        val y0 = (surfaceHeight - ceil(ub).toInt()).coerceIn(0, surfaceHeight)
        val y1 = (surfaceHeight - floor(ut).toInt()).coerceIn(0, surfaceHeight)
        if (x1 <= x0 || y1 <= y0) { repaintPartial = false; return REPAINT_NONE }
        repaintRect[0] = x0; repaintRect[1] = y0; repaintRect[2] = x1 - x0; repaintRect[3] = y1 - y0
        repaintPartial = true
        return REPAINT_PART
    }

    /** Forces the next frames that reuse an older buffer to repaint everything. */
    private fun noteFullRepaint() {
        repaintHistory[repaintFrame % REPAINT_HISTORY][0] = Float.NaN
        repaintFrame++
        repaintPartial = false
    }

    private fun bufferAge(): Int {
        val display = android.opengl.EGL14.eglGetCurrentDisplay()
        val surface = android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_DRAW)
        return if (android.opengl.EGL14.eglQuerySurface(display, surface, EGL_BUFFER_AGE, ageQuery, 0)) ageQuery[0] else 0
    }

    /** Fills [out] with the panel's drawing state; true when it differs from last frame's. */
    private fun panelSignature(p: GlassPanel, i: Int, live: Boolean, out: FloatArray): Boolean {
        var n = 0
        fun put(v: Float) { out[n++] = v }
        put(if (live) 1f else 0f); put(p.left); put(p.top); put(p.right); put(p.bottom); put(p.cornerRadius)
        put(p.maskAmount); put(p.flow); put(p.trailLeft); put(p.trailTop); put(p.trailRight); put(p.trailBottom)
        put(if (p.musicHost) 1f else 0f); put(p.musicX); put(p.musicY); put(p.musicHalfWidth); put(p.musicHalfHeight)
        put(p.musicJoin); put(p.recoilRight); put(p.inputProgress); put(p.widgetTransfer); put(p.clockTransfer)
        put(p.flatness); put(if (p.dynamic) 1f else 0f); put(homeShift)
        for (e in p.musicExtra) put(e)
        put(if (i == 1) clockRoom else 0f); put(if (i == 0) waveReveal else 0f)
        if (i == 0 || i == PAUSED_MUSIC_PANEL) {
            put(drawingPausedMusic.glow);put(drawingPausedMusic.squish)
            put((drawingPausedMusic.primary and 0xFFFFFF).toFloat())
            put((drawingPausedMusic.secondary and 0xFFFFFF).toFloat())
            put((drawingPausedMusic.tertiary and 0xFFFFFF).toFloat())
        }
        val sig = panelSignatures[i]
        var changed = false
        for (k in 0 until n) if (sig[k] != out[k] && !(sig[k].isNaN() && out[k].isNaN())) { changed = true; break }
        return changed
    }

    /** Window-pixel bounds a live panel can draw into; false when it may cover anything. */
    private fun panelRepaintBounds(p: GlassPanel, i: Int, out: FloatArray): Boolean {
        if (p.inputProgress > 0f || p.widgetTransfer >= 0f || p.clockTransfer >= 0f) return false
        val d = displayDensity
        if (i == 1 && clockFromSnapshots(p)) {
            // Both clock poses; ensureClockSnapshots pads them for the rim.
            if (clockSnapRegion[2] <= clockSnapRegion[0]) return false
            clockSnapRegion.copyInto(out); return true
        }
        var l = p.left; var t = p.top - homeShift; var r = p.right + max(0f, p.recoilRight); var b = p.bottom - homeShift
        if (p.flow > 0f && p.trailRight > p.trailLeft) {
            l = min(l, p.trailLeft); t = min(t, p.trailTop - homeShift); r = max(r, p.trailRight); b = max(b, p.trailBottom - homeShift)
        }
        if (p.musicHost || i == 3) {
            val j = p.musicJoin
            if (p.musicHalfWidth > 0f) {
                l = min(l, p.musicX - p.musicHalfWidth - j); r = max(r, p.musicX + p.musicHalfWidth + j)
                t = min(t, p.musicY - p.musicHalfHeight - j - homeShift); b = max(b, p.musicY + p.musicHalfHeight + j - homeShift)
            }
            for (e in 0..1) {
                val o = e * 4
                if (p.musicExtra[o + 2] <= 0f) continue
                l = min(l, p.musicExtra[o] - p.musicExtra[o + 2] - j); r = max(r, p.musicExtra[o] + p.musicExtra[o + 2] + j)
                t = min(t, p.musicExtra[o + 1] - p.musicExtra[o + 3] - j - homeShift)
                b = max(b, p.musicExtra[o + 1] + p.musicExtra[o + 3] + j - homeShift)
            }
        }
        if (i == 2) b = max(b, p.top + 40f * d)
        if (r <= l || b <= t) { out.fill(0f); return true }
        // Rim antialiasing, shadow and liquid-union reach beyond the shape itself.
        val pad = 24f * d + p.flow
        out[0] = l - pad; out[1] = t - pad; out[2] = r + pad; out[3] = b + pad
        return true
    }


    /** Pose [w] of rest geometry [rest] (panel l,t,r,b then mask l,t,r,b, window px) into [out]. */
    private fun clockPoseOf(rest: FloatArray, w: Float, out: FloatArray) {
        val scale = 1f - (1f - clockRoomScale) * w
        val lift = clockRoomLift * w
        val cx = (rest[0] + rest[2]) * .5f; val cy = (rest[1] + rest[3]) * .5f
        for (i in 0 until 8) out[i] = if (i % 2 == 0) cx + (rest[i] - cx) * scale
            else cy + (rest[i] - cy) * scale + lift
    }

    /** Maps window point ([x], [y]) shown at pose [from] to where it sits at pose [to]. */
    private fun clockMap(x: Float, y: Float, from: Float, to: Float, out: FloatArray, at: Int) {
        val sFrom = 1f - (1f - clockRoomScale) * from; val sTo = 1f - (1f - clockRoomScale) * to
        val cx = (clockRest[0] + clockRest[2]) * .5f; val cy = (clockRest[1] + clockRest[3]) * .5f
        val rx = cx + (x - cx) / sFrom; val ry = cy + (y - clockRoomLift * from - cy) / sFrom
        out[at] = cx + (rx - cx) * sTo; out[at + 1] = cy + (ry - cy) * sTo + clockRoomLift * to
    }

    /**
     * Draws the clock at its current room pose by blending full-resolution renders of its two
     * resting poses, each moved to the current transform. Scaling down a full-resolution render
     * stays crisp, and the room render is exactly what the clock settles into, so nothing pops.
     */
    private fun drawClockFromSnapshots(panel: GlassPanel): Boolean {
        val program = assetProgram ?: return false
        if (program.id == 0 || currentMask == null || panel.maskAmount < .999f || drawingBrowse != null) return false
        val w = clockRoom.coerceIn(0f, 1f)
        // Layout geometry, not the moving pose: both snapshots and every frame share one origin.
        synchronized(publishedClockRest) { publishedClockRest.copyInto(clockRest) }
        if (clockRest[2] <= clockRest[0] || clockRest[6] <= clockRest[4]) return false
        if (!ensureClockSnapshots(panel)) return false
        val sx = surfaceWidth.toFloat() / max(1, windowWidth); val sy = surfaceHeight.toFloat() / max(1, windowHeight)
        val r = clockSnapRegion
        program.use()
        GLES20.glUniform1i(program.u("uAsset"), 4)
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        for (k in 0..1) {
            // A short handover mid-motion keeps the two poses from reading as a double image.
            val handover = LiquidMotion.smooth(.4f, .6f, w)
            val alpha = if (k == 0) 1f - handover else handover
            if (alpha <= .002f) continue
            clockMap(r[0], r[1], k.toFloat(), w, clockPose, 0)
            clockMap(r[2], r[3], k.toFloat(), w, clockPose, 2)
            val l = clockPose[0] * sx; val t = clockPose[1] * sy
            val rr = clockPose[2] * sx; val b = clockPose[3] * sy
            bindTexture(4, clockSnapTextures[if (clockSnapPose >= 0) 0 else k])
            // Framebuffer textures are bottom-up; a negative height flips the lookup.
            GLES20.glUniform4f(program.u("uAssetRect"), l, b, rr - l, t - b)
            GLES20.glUniform1f(program.u("uAlpha"), alpha)
            bindQuad(program, l / surfaceWidth * 2f - 1f, 1f - b / surfaceHeight * 2f,
                rr / surfaceWidth * 2f - 1f, 1f - t / surfaceHeight * 2f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        return true
    }

    /** Renders the clock's rest and room poses once per time/wallpaper/layout change. */
    private fun ensureClockSnapshots(panel: GlassPanel): Boolean {
        // Motion uses live glass. At either resting endpoint only that pose is sampled,
        // so retain one image and reuse its storage when the opposite endpoint settles.
        val pose = if (optimized() && (clockRoom == 0f || clockRoom == 1f)) clockRoom.toInt() else -1
        // Compare the same cache inputs without boxing numbers or allocating lists each frame.
        val sameInputs = clockSnapValid && clockSnapPose == pose && clockSnapMask === currentMask &&
            clockSnapIds[0] == sharpTexture && clockSnapIds[1] == blurTexture &&
            clockSnapIds[2] == surfaceWidth && clockSnapIds[3] == surfaceHeight &&
            clockSnapInputs[0] == clockRoomScale && clockSnapInputs[1] == clockRoomLift &&
            (0..7).all { clockSnapInputs[it + 2] == kotlin.math.round(clockRest[it]) }
        if (sameInputs && clockSnapFramebuffers[0] != 0) return true
        val pad = 40f * displayDensity
        clockPoseOf(clockRest, 1f, clockPose)
        val reg = clockSnapRegion
        reg[0] = min(min(clockRest[0], clockRest[4]), min(clockPose[0], clockPose[4])) - pad
        reg[1] = min(min(clockRest[1], clockRest[5]), min(clockPose[1], clockPose[5])) - pad
        reg[2] = max(max(clockRest[2], clockRest[6]), max(clockPose[2], clockPose[6])) + pad
        reg[3] = max(max(clockRest[3], clockRest[7]), max(clockPose[3], clockPose[7])) + pad
        val sx = surfaceWidth.toFloat() / max(1, windowWidth); val sy = surfaceHeight.toFloat() / max(1, windowHeight)
        reg[0] = floor(reg[0] * sx) / sx; reg[1] = floor(reg[1] * sy) / sy
        reg[2] = ceil(reg[2] * sx) / sx; reg[3] = ceil(reg[3] * sy) / sy
        val width = ((reg[2] - reg[0]) * sx).toInt(); val height = ((reg[3] - reg[1]) * sy).toInt()
        if (width <= 0 || height <= 0) return false
        if (width != clockSnapWidth || height != clockSnapHeight || clockSnapFramebuffers[0] == 0 ||
            (clockSnapPose >= 0) != (pose >= 0)) {
            releaseClockSnapshots()
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + 7)
            val count = if (pose >= 0) 1 else 2
            GLES20.glGenTextures(count, clockSnapTextures, 0)
            GLES30.glGenFramebuffers(count, clockSnapFramebuffers, 0)
            for (k in 0 until count) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, clockSnapTextures[k])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clockSnapFramebuffers[if (pose >= 0) 0 else k])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, clockSnapTextures[k], 0)
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    releaseClockSnapshots(); return false
                }
            }
            clockSnapWidth = width; clockSnapHeight = height
        }
        bindTexture(0, sharpTexture); bindTexture(1, blurTexture)
        bindTexture(2, maskTexture); bindTexture(3, normalsTexture)
        // Render each pose in place: the viewport keeps window coordinates, the origin
        // uniform tells the shader where this small target sits on screen.
        val originX = reg[0] * sx; val originY = surfaceHeight - reg[3] * sy
        val saved = floatArrayOf(panel.left, panel.top, panel.right, panel.bottom, maskLeft, maskTop, maskRight, maskBottom)
        val savedTrail = floatArrayOf(panel.trailLeft, panel.trailTop, panel.trailRight, panel.trailBottom)
        val savedFlow = panel.flow
        try {
            for (k in 0..1) {
                if (pose >= 0 && k != pose) continue
                clockPoseOf(clockRest, k.toFloat(), clockPose)
                panel.left = clockPose[0]; panel.top = clockPose[1]; panel.right = clockPose[2]; panel.bottom = clockPose[3]
                maskLeft = clockPose[4]; maskTop = clockPose[5]; maskRight = clockPose[6]; maskBottom = clockPose[7]
                panel.trailLeft = panel.left; panel.trailTop = panel.top
                panel.trailRight = panel.right; panel.trailBottom = panel.bottom; panel.flow = 0f
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clockSnapFramebuffers[if (pose >= 0) 0 else k])
                GLES20.glViewport(-originX.toInt(), -originY.toInt(), surfaceWidth, surfaceHeight)
                rasterOriginX = originX; rasterOriginY = originY
                GLES20.glClearColor(0f, 0f, 0f, 0f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glEnable(GLES20.GL_BLEND)
                // Premultiplied like the panel exports; the asset program un-premultiplies.
                GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA,
                    GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                drawPanelAt(panel)
            }
        } finally {
            panel.left = saved[0]; panel.top = saved[1]; panel.right = saved[2]; panel.bottom = saved[3]
            maskLeft = saved[4]; maskTop = saved[5]; maskRight = saved[6]; maskBottom = saved[7]
            panel.trailLeft = savedTrail[0]; panel.trailTop = savedTrail[1]
            panel.trailRight = savedTrail[2]; panel.trailBottom = savedTrail[3]; panel.flow = savedFlow
            rasterOriginX = 0f; rasterOriginY = 0f
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            panelBlend()
        }
        clockSnapMask = currentMask
        clockSnapIds[0] = sharpTexture; clockSnapIds[1] = blurTexture
        clockSnapIds[2] = surfaceWidth; clockSnapIds[3] = surfaceHeight
        clockSnapInputs[0] = clockRoomScale; clockSnapInputs[1] = clockRoomLift
        for (i in 0..7) clockSnapInputs[i + 2] = kotlin.math.round(clockRest[i])
        clockSnapPose = pose
        clockSnapValid = true
        return true
    }

    /**
     * Draws a morphing panel (the clock opening into the input widget) into a small offscreen
     * target at [INPUT_MOTION_SCALE] and scales just that region into the native frame. The
     * morph is the only expensive shape on screen, so the wallpaper, dock and nav keep their
     * native resolution while it plays instead of the whole frame dropping to motion resolution.
     */
    private fun drawPanelReduced(panel: GlassPanel, scale: Float): Boolean {
        val program = assetProgram ?: return false
        if (program.id == 0 || !ensureReducedTarget()) return false
        val sx = surfaceWidth.toFloat() / max(1, windowWidth); val sy = surfaceHeight.toFloat() / max(1, windowHeight)
        val d = displayDensity * sx
        // Everything the morph can cover: its rect, the input row that spreads from its
        // centre, and the widget that rises to the offset row, with room for the rim and trail.
        val cx = (panel.left + panel.right) * .5f * sx
        val cy = ((panel.top + panel.bottom) * .5f + panel.inputOffsetY) * sy
        val pad = 32f * d + panel.flow * sx
        val l = floor(min(panel.left * sx, cx - 300f * d) - pad).coerceIn(0f, surfaceWidth.toFloat())
        val r = ceil(max(panel.right * sx, cx + 300f * d) + pad).coerceIn(0f, surfaceWidth.toFloat())
        val t = floor(min(panel.top * sy, cy - 110f * d) - pad).coerceIn(0f, surfaceHeight.toFloat())
        val b = ceil(max(panel.bottom * sy, cy + 110f * d) + pad).coerceIn(0f, surfaceHeight.toFloat())
        if (r <= l || b <= t) return true
        val w = min(reducedWidth, ceil((r - l) * scale).toInt()); val h = min(reducedHeight, ceil((b - t) * scale).toInt())
        // The region's corner sits at the target origin; the viewport keeps scaled screen coordinates.
        val originX = l * scale; val originY = (surfaceHeight - b) * scale
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, reducedFramebuffer)
        GLES20.glViewport(-originX.toInt(), -originY.toInt(), (surfaceWidth * scale).toInt(), (surfaceHeight * scale).toInt())
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        rasterX = scale; rasterY = scale
        rasterOriginX = originX.toInt().toFloat(); rasterOriginY = originY.toInt().toFloat()
        // Premultiplied like the clock snapshots; the asset program un-premultiplies.
        GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA,
            GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        try { drawPanel(panel) } finally {
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            rasterX = 1f; rasterY = 1f; rasterOriginX = 0f; rasterOriginY = 0f
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            panelBlend()
        }
        program.use()
        bindTexture(4, reducedTexture)
        GLES20.glUniform1i(program.u("uAsset"), 4)
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        // The whole target spans reducedWidth/scale screen px from the region's bottom-left; bottom-up.
        GLES20.glUniform4f(program.u("uAssetRect"), l - (originX - originX.toInt()) / scale,
            b + (originY - originY.toInt()) / scale, reducedWidth / scale, -reducedHeight / scale)
        GLES20.glUniform1f(program.u("uAlpha"), 1f)
        bindQuad(program, l / surfaceWidth * 2f - 1f, 1f - b / surfaceHeight * 2f,
            r / surfaceWidth * 2f - 1f, 1f - t / surfaceHeight * 2f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        return true
    }

    private fun ensureReducedTarget(): Boolean {
        // Sized for the larger scale; each draw uses only its own corner of it.
        val target = max(INPUT_MOTION_SCALE, ROOM_MOTION_SCALE)
        val w = ceil(surfaceWidth * target).toInt(); val h = ceil(surfaceHeight * target).toInt()
        if (reducedFramebuffer != 0 && reducedWidth == w && reducedHeight == h) return true
        releaseReducedTarget()
        // Keep scratch allocations off the optical lookup's persistent unit 6.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + 7)
        GLES20.glGenTextures(1, textureId, 0); reducedTexture = textureId[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, reducedTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES30.glGenFramebuffers(1, framebufferId, 0); reducedFramebuffer = framebufferId[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, reducedFramebuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, reducedTexture, 0)
        val complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        reducedWidth = w; reducedHeight = h
        if (!complete) releaseReducedTarget()
        return complete
    }

    private fun releaseReducedTarget() {
        if (reducedFramebuffer != 0) { framebufferId[0] = reducedFramebuffer; GLES30.glDeleteFramebuffers(1, framebufferId, 0) }
        if (reducedTexture != 0) { textureId[0] = reducedTexture; GLES20.glDeleteTextures(1, textureId, 0) }
        reducedFramebuffer = 0; reducedTexture = 0; reducedWidth = 0; reducedHeight = 0
    }

    private fun releaseClockSnapshots() {
        if (clockSnapFramebuffers[0] != 0) GLES30.glDeleteFramebuffers(2, clockSnapFramebuffers, 0)
        if (clockSnapTextures[0] != 0) GLES20.glDeleteTextures(2, clockSnapTextures, 0)
        clockSnapFramebuffers.fill(0); clockSnapTextures.fill(0)
        clockSnapWidth = 0; clockSnapHeight = 0; clockSnapValid = false; clockSnapMask = null; clockSnapPose = -2
    }

    private fun drawPanelAsset(panel: GlassPanel, hostBase: Boolean = false): Boolean {
        if (drawingBrowse != null || rasterX != 1f) return false
        if ((panel === panels[0] && (drawingWave.amount > 0f || drawingPlayer.progress > 0f)) || exportingPanels || currentWallpaper?.canyonGlass != true || (panel.dynamic && panel !== panels[0]) || (panel.musicHost && !hostBase) ||
            panel.flow > 0f || panel.inputProgress > 0f || surfaceWidth != 1920 || surfaceHeight != 1080) return false
        val index = when { panel === panels[0] -> 0; panel === panels[2] -> 2; else -> return false }
        val texture = if (index == 0) navAssetTexture else dockAssetTexture
        val program = assetProgram ?: return false
        if (texture == 0 || program.id == 0) return false
        val sx = surfaceWidth.toFloat() / max(1, windowWidth)
        val sy = surfaceHeight.toFloat() / max(1, windowHeight)
        val l = floor(panel.left * sx); val t = floor(panel.top * sy)
        val r = ceil(panel.right * sx); val b = ceil(panel.bottom * sy)
        // Baked refraction is specific to these wallpaper coordinates; other layouts use live glass.
        if (index == 0 && (l != 730f || t != 60f || r != 1189f || b != 124f)) return false
        if (index == 2 && (l != 112f || t != 780f || r != 1808f || b != 1020f)) return false
        program.use()
        bindTexture(4, texture)
        GLES20.glUniform1i(program.u("uAsset"), 4)
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES20.glUniform4f(program.u("uAssetRect"), l, t, r - l, b - t)
        GLES20.glUniform1f(program.u("uAlpha"), 1f)
        bindQuad(program, l / surfaceWidth * 2f - 1f, 1f - b / surfaceHeight * 2f,
            r / surfaceWidth * 2f - 1f, 1f - t / surfaceHeight * 2f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (loggedAssets and (1 shl index) == 0) {
            Log.i("GlassAssets", "Drawing bundled canyon PNG: " + if (index == 0) "nav" else "dock")
            loggedAssets = loggedAssets or (1 shl index)
        }
        return true
    }

    private val waveColorAnchors = FloatArray(16)
    private val waveRectScratch = FloatArray(4)
    private var waveReveal = NO_REVEAL_LIMIT

    /** One light field follows the pill into the controls, independent of the glass handoff. */
    private fun playerWaveExpansion(): Float = LiquidMotion.smooth(.42f, .90f, drawingPlayer.progress)

    private fun waveRect(panel: GlassPanel, sx: Float, sy: Float) {
        val p = drawingPlayer
        val playerLight = p.progress > 0f && (panel === panels[0] || panel === panels[1])
        val expanded = if (playerLight) playerWaveExpansion() else 0f
        // Using the morphing panel bounds here made the wave jump from pill-height
        // to full-card-height at PILL_LAND. Keep its two endpoints stable instead.
        val left = (if (playerLight) p.left else panel.left) * sx
        val right = (if (playerLight) p.right else panel.right) * sx
        val top = (if (playerLight) p.top else panel.top) * sy
        val bottom = (if (playerLight) p.bottom else panel.bottom) * sy
        val controlsBottom = (if (p.waveBottom > p.expandedTop) p.waveBottom else p.expandedBottom) * sy
        val inset = min(clockOpticalDepth(sx) + 6f * sx, (right - left) * .22f)
        val waveTop = p.expandedTop * sy + (controlsBottom - p.expandedTop * sy) * .24f
        waveRectScratch[0] = left + ((p.expandedLeft * sx + inset) - left) * expanded
        waveRectScratch[1] = top + (waveTop - top) * expanded
        waveRectScratch[2] = right + ((p.expandedRight * sx - inset) - right) * expanded
        waveRectScratch[3] = bottom + (controlsBottom - bottom) * expanded
    }

    private fun waveAmount(panel: GlassPanel): Float {
        // Keep the music light steady while the pill expands and contracts.
        return if (!exportingPanels && (panel === panels[0] ||
            (panel === panels[1] && drawingPlayer.progress > 0f))) drawingWave.amount else 0f
    }

    /** Four moving color pools have their own clock, independent of ribbon phase/audio. */
    private fun updateWaveColorAnchors() {
        val t = drawingWave.time.toDouble()
        for (i in 0..3) {
            val at = i * 4
            val phase = i * 1.73
            waveColorAnchors[at] = (.5 + .44 * kotlin.math.sin(t * (.27 + i * .037) + phase)).toFloat()
            waveColorAnchors[at + 1] = (.5 + .43 * kotlin.math.cos(t * (.21 + i * .029) + phase * 1.41)).toFloat()
            waveColorAnchors[at + 2] = when (i) { 0 -> 0f; 1 -> 1f; 2 -> .24f; else -> .78f }
            waveColorAnchors[at + 3] = .48f + i * .055f
        }
    }

    /** The player bevel ends one clock-stroke radius inside its signed contour. */
    private fun clockOpticalDepth(sx: Float): Float {
        val maskScale = (maskRight - maskLeft) * sx / max(1, currentMask?.distance?.width ?: 1)
        return max(1f, (currentMask?.strokeRadiusPx ?: 20f) * maskScale)
    }

    private fun setWaveUniforms(program: Program, panel: GlassPanel) {
        GLES20.glUniform1f(program.u("uAdaptiveContrast"), if (debugDisableAdaptiveContrast) 0f else 1f)
        GLES20.glUniform1f(program.u("uDockFinish"), if (panel === panels[2]) 1f else 0f)
        GLES20.glUniform1f(program.u("uFineLod"), fineLod(panel))
        GLES20.glUniform1f(program.u("uNeutralLift"), if (isPlayerControl(panel)) 0f else .035f)
        setSurfaceLight(program, panel)
        GLES20.glUniform1f(program.u("uPlayerMaterial"), if ((panel === panels[4] || panel === panels[5]) && drawingBrowse != null) 1f else if (panel === panels[0] || (panel === panels[1] && drawingPlayer.progress > 0f)) playerWaveExpansion() else 0f)
        GLES20.glUniform4fv(program.u("uWaveUv"), 1, waveUv, 0)
        GLES20.glUniform4fv(program.u("uWaveAnchors[0]"), 4, waveColorAnchors, 0)
        val wave = drawingWave
        GLES20.glUniform4f(program.u("uWave"), wave.energy, wave.time, waveAmount(panel), wave.bass)
        GLES20.glUniform3f(program.u("uWavePulse"), wave.vocalPulse, wave.bassPulse, wave.highPulse)
        GLES20.glUniform1f(program.u("uWaveHighs"), wave.highs)
        GLES20.glUniform1f(program.u("uWaveMotion"), wave.motion)
        GLES20.glUniform3f(program.u("uWaveColor"), android.graphics.Color.red(wave.color) / 255f,
            android.graphics.Color.green(wave.color) / 255f, android.graphics.Color.blue(wave.color) / 255f)
        GLES20.glUniform3f(program.u("uWaveSecondary"), android.graphics.Color.red(wave.secondary) / 255f,
            android.graphics.Color.green(wave.secondary) / 255f, android.graphics.Color.blue(wave.secondary) / 255f)
        GLES20.glUniform3f(program.u("uWaveTertiary"), android.graphics.Color.red(wave.tertiary) / 255f,
            android.graphics.Color.green(wave.tertiary) / 255f, android.graphics.Color.blue(wave.tertiary) / 255f)
    }

    /** Four broad surrounding colors, computed per panel rather than sampled per fragment. */
    private fun setSurfaceLight(program: Program, panel: GlassPanel) {
        val shoulder = program.u("uShoulderLimit")
        if (shoulder < 0) return
        val environment = currentWallpaper?.environment
        if (environment == null || environmentCrop[2] <= 0f || environmentCrop[3] <= 0f) {
            environmentColors.fill(1f)
            environmentAccents.fill(1f)
        } else {
            val sx = if (windowWidth > 0) surfaceWidth.toFloat() / windowWidth else 1f
            val sy = if (windowHeight > 0) surfaceHeight.toFloat() / windowHeight else 1f
            val l = panel.left * sx; val r = panel.right * sx
            val t = panel.top * sy; val b = panel.bottom * sy
            val x = (l + r) * .5f; val y = (t + b) * .5f
            val reach = min(48f * sx, max(12f * sx, (b - t) * .25f))
            fun sample(px: Float, py: Float, offset: Int) {
                val u=(px-environmentCrop[0])/environmentCrop[2]
                val v=(py-environmentCrop[1])/environmentCrop[3]
                environment.sample(u,v,environmentColors,offset)
                environment.sampleAccent(u,v,environmentAccents,offset)
            }
            sample(x, t - reach, 0); sample(r + reach, y, 3)
            sample(x, b + reach, 6); sample(l - reach, y, 9)
        }
        // Reduce the four surrounding colors to an ambient term and two gradients.
        // The GPU only needs two multiply-adds, not four weights and a normalization.
        val strength = if (debugDisableSurfaceLight) 0f else .55f
        for (c in 0..2) {
            val top = environmentColors[c]; val right = environmentColors[3+c]
            val bottom = environmentColors[6+c]; val left = environmentColors[9+c]
            environmentLighting[c] = 1f - strength + strength * (top + right + bottom + left) * .25f
            environmentLighting[3+c] = (right - left) * strength * .25f
            environmentLighting[6+c] = (bottom - top) * strength * .25f
        }
        GLES20.glUniform3fv(program.u("uEnvironment[0]"), 3, environmentLighting, 0)
        var accentScore = 0f
        var accentWeight = 0f
        var accentR = 0f; var accentG = 0f; var accentB = 0f
        for (at in 0..9 step 3) {
            val r = environmentAccents[at]; val g = environmentAccents[at+1]; val b = environmentAccents[at+2]
            val peak = maxOf(r,g,b)
            val chroma = (peak-minOf(r,g,b))/max(peak,.001f)
            val score = chroma*(r*.2126f+g*.7152f+b*.0722f)
            // Blend the colored surroundings continuously. Choosing just the
            // strongest sample made the reflection jump hue when two traded places.
            val weight = score * score
            val divisor = max(peak, .001f)
            accentR += r / divisor * weight
            accentG += g / divisor * weight
            accentB += b / divisor * weight
            accentWeight += weight
            accentScore = max(accentScore, score)
        }
        GLES20.glUniform4f(program.u("uEnvironmentAccent"),
            if (accentWeight > .000001f) accentR / accentWeight else 1f,
            if (accentWeight > .000001f) accentG / accentWeight else 1f,
            if (accentWeight > .000001f) accentB / accentWeight else 1f,
            (accentScore*2.5f).coerceIn(0f,.8f))
        val sx = if (windowWidth > 0) surfaceWidth.toFloat() / windowWidth else 1f
        val halfSize = min(panel.right-panel.left,panel.bottom-panel.top) * .5f * sx
        // 30% of the full cross-section = 60% of its half-size. This limit
        // scales with geometry instead of flattening larger glass at 18–24px.
        GLES20.glUniform1f(shoulder, max(1f*sx, halfSize*BEND_HALF_FRACTION))
    }

    /** A subpixel scattering scale from the existing wallpaper mip chain. */
    private fun fineLod(panel: GlassPanel): Float = if (isPlayerControl(panel)) 0f else
        (kotlin.math.ln(max(1f, 2f*textureWidth/max(crop[2],1f)))/kotlin.math.ln(2f)).coerceIn(0f,4f)

    /**
     * While the player animates (or is open), the wave covers a large card and was the
     * costliest part of each frame. Render it once at reduced resolution; the glass then
     * samples this soft glow instead of re-evaluating every strand per full-res pixel.
     */
    private fun renderWaveTexture() {
        waveTexReady = false
        val panel = panels[0]
        val baseProgram = waveProgram ?: return
        val program = if (settledWaveOptimized()) when {
            drawingPlayer.progress >= .90f -> settledWaveProgram?.takeIf { it.id != 0 } ?: baseProgram
            drawingPlayer.progress <= .42f -> compactWaveProgram?.takeIf { it.id != 0 } ?: baseProgram
            else -> baseProgram
        } else baseProgram
        if (program.id == 0 || drawingPlayer.progress <= 0f || panel.right <= panel.left || waveAmount(panel) <= 0f) return
        val slot = if (drawingPlayer.progress >= 1f) 1 else 0
        val div = if (slot == 1) WAVE_DIV_REST else WAVE_DIV
        val sx = if (windowWidth > 0) surfaceWidth.toFloat() / windowWidth else 1f
        val sy = if (windowHeight > 0) surfaceHeight.toFloat() / windowHeight else 1f
        waveRect(panel, sx, sy)
        // The light now has stable bounds throughout the morph. Shade that strip
        // plus a lens/bloom guard, rather than every empty pixel in the tall card.
        val reach = 70f * sx
        val strip = !debugFullWaveRegion || drawingPlayer.progress >= 1f
        val l = (if (strip) waveRectScratch[0] else min(panel.left * sx, waveRectScratch[0])) - reach
        val r = (if (strip) waveRectScratch[2] else max(panel.right * sx, waveRectScratch[2])) + reach
        val t = (if (strip) waveRectScratch[1] else min(panel.top * sy, waveRectScratch[1])) - reach
        val b = (if (strip) waveRectScratch[3] else max(panel.bottom * sy, waveRectScratch[3])) + reach
        val fullW = max(1, (surfaceWidth / div).toInt())
        val fullH = max(1, (surfaceHeight / div).toInt())
        val sx0 = max(0, (l / div).toInt() - 2); val sx1 = min(fullW, (r / div).toInt() + 2)
        val sy0 = max(0, ((surfaceHeight - b) / div).toInt() - 2)
        val sy1 = min(fullH, ((surfaceHeight - t) / div).toInt() + 2)
        // Keep the original texel grid, lens guard and half-float precision; omit unused margins.
        val compact=resourceOptimized() && slot == 1
        val originX=if(compact) sx0.coerceIn(0,fullW-1) else 0
        val origin=if(compact) sy0.coerceIn(0,fullH-1) else 0
        val w=if(compact) (sx1-originX).coerceAtLeast(1) else fullW
        val h=if(compact) (sy1-origin).coerceAtLeast(1) else fullH
        val waveScissor = waveScissors[slot]
        var waveFramebuffer = waveFramebuffers[slot]
        var waveTexture = waveTextures[slot]
        if (waveFramebuffer == 0 || waveTexWidths[slot] != w || waveTexHeights[slot] != h) {
            if (waveFramebuffer != 0) { framebufferId[0] = waveFramebuffer; GLES30.glDeleteFramebuffers(1, framebufferId, 0) }
            if (waveTexture != 0) { textureId[0] = waveTexture; GLES20.glDeleteTextures(1, textureId, 0) }
            waveFramebuffers[slot]=0;waveTextures[slot]=0
            GLES20.glGenTextures(1, textureId, 0)
            waveTexture = textureId[0]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + 7)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, waveTexture)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            // Half float keeps the over-bright crossings (> 1.0) the glass shader expects.
            GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
                GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
            GLES30.glGenFramebuffers(1, framebufferId, 0)
            waveFramebuffer = framebufferId[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, waveFramebuffer)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, waveTexture, 0)
            val complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (!complete) {
                Log.w("GlassSurface", "Wave texture unavailable; drawing the wave per pixel")
                framebufferId[0] = waveFramebuffer; GLES30.glDeleteFramebuffers(1, framebufferId, 0)
                textureId[0] = waveTexture; GLES20.glDeleteTextures(1, textureId, 0)
                releaseWaves()
                waveProgram = null
                return
            }
            waveTexWidths[slot] = w; waveTexHeights[slot] = h
            waveFramebuffers[slot] = waveFramebuffer; waveTextures[slot] = waveTexture
            Log.d("GlassSurface", "Music wave storage=${w}x${h} grid=${fullW}x${fullH}")
            // A fresh texture holds garbage: the first frame clears all of it.
            waveScissor[0] = 0; waveScissor[1] = 0; waveScissor[2] = w; waveScissor[3] = h
        }
        if (waveOrigins[slot][0] != originX || waveOrigins[slot][1] != origin) {
            waveScissor[0]=0;waveScissor[1]=0;waveScissor[2]=w;waveScissor[3]=h
            waveOrigins[slot][0]=originX;waveOrigins[slot][1]=origin
        }
        waveUv[0]=fullW.toFloat()/w;waveUv[1]=fullH.toFloat()/h
        waveUv[2]=-originX.toFloat()/w;waveUv[3]=-origin.toFloat()/h
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, waveFramebuffer)
        GLES20.glViewport(-originX, -origin, fullW, fullH)
        GLES20.glDisable(GLES20.GL_BLEND)
        // Clear and shade only the wave's own region (plus last frame's, so a shrinking
        // wave leaves nothing behind). Resting storage contains only that guarded strip.
        val cx0 = min(sx0-originX, waveScissor[0]); val cy0 = min(sy0-origin, waveScissor[1])
        val cx1 = max(sx1-originX, waveScissor[2]); val cy1 = max(sy1-origin, waveScissor[3])
        waveScissor[0] = sx0-originX; waveScissor[1] = sy0-origin; waveScissor[2] = sx1-originX; waveScissor[3] = sy1-origin
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(cx0, cy0, max(0, cx1 - cx0), max(0, cy1 - cy0))
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glScissor(sx0-originX, sy0-origin, max(0, sx1 - sx0), max(0, sy1 - sy0))
        program.use()
        setWaveUniforms(program, panel)
        GLES20.glUniform4f(program.u("uWaveRect"), waveRectScratch[0], waveRectScratch[1], waveRectScratch[2], waveRectScratch[3])
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES20.glUniform1f(program.u("uWaveDiv"), div)
        GLES20.glUniform2f(program.u("uWaveOrigin"), originX.toFloat(), origin.toFloat())
        bindQuad(program, l / surfaceWidth * 2f - 1f, 1f - b / surfaceHeight * 2f,
            r / surfaceWidth * 2f - 1f, 1f - t / surfaceHeight * 2f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        bindTexture(WAVE_UNIT, waveTexture)
        waveTexReady = true
    }

    private fun playerJoin(progress: Float): Float = LiquidMotion.smooth(.42f, PILL_LAND, progress)

    /** The clock's morph progress at a given opening progress. */
    private fun playerClockTransfer(p: Float): Float = (p / CANVAS_FORMED).coerceIn(0f, 1f)

    /**
     * How far the card-shaped body has filled out, 0..1. It starts as the ink first pools
     * and keeps growing while the digits are still pouring in, so there is no orb stage.
     */
    private fun playerCanvasGrowth(p: Float): Float {
        val e = LiquidMotion.smooth(.16f, 1f, playerClockTransfer(p))
        return 1f - (1f - e) * (1f - e) * .6f - (1f - e) * .4f
    }

    /** The growing body's half size in root px, from a small card to the full canvas. */
    private fun playerCanvasHalf(p: MusicPlayerFrame, out: FloatArray) {
        val canvasTop = p.bottom + CANVAS_GAP * displayDensity
        val fullW = (p.expandedRight - p.expandedLeft) * .5f
        val fullH = (p.expandedBottom - canvasTop) * .5f
        val g = playerCanvasGrowth(p.progress)
        // Nearly card-sized from the start: the ink fills a forming card rather than
        // inflating one from a small bubble.
        out[0] = fullW * (.72f + .28f * g)
        out[1] = fullH * (.48f + .52f * g)
    }

    private fun drawPanel(panel: GlassPanel) {
        val shift = homeShift
        if (shift == 0f || !(panel === panels[0] || panel === panels[1] || panel === panels[3] ||
                panel === panels[CONTINUE_PANEL] || panel === panels[PAUSED_MUSIC_PANEL])) {
            drawPanelAt(panel); return
        }
        // Nav, clock and pill glass ride up with their native views. Shift a copy of their
        // geometry for this draw only, so the UI thread's values stay authoritative.
        if (panel.bottom - shift < 0f && panel.musicY + panel.musicHalfHeight - shift < 0f) return
        val top = panel.top; val bottom = panel.bottom
        val trailTop = panel.trailTop; val trailBottom = panel.trailBottom; val musicY = panel.musicY
        val mTop = maskTop; val mBottom = maskBottom
        val extraY1 = panel.musicExtra[1]; val extraY5 = panel.musicExtra[5]
        panel.top -= shift; panel.bottom -= shift
        panel.trailTop -= shift; panel.trailBottom -= shift; panel.musicY -= shift
        panel.musicExtra[1] -= shift; panel.musicExtra[5] -= shift
        maskTop -= shift; maskBottom -= shift
        try { drawPanelAt(panel) } finally {
            panel.top = top; panel.bottom = bottom
            panel.trailTop = trailTop; panel.trailBottom = trailBottom; panel.musicY = musicY
            panel.musicExtra[1]=extraY1; panel.musicExtra[5]=extraY5
            maskTop = mTop; maskBottom = mBottom
        }
    }

    private fun drawPanelAt(panel: GlassPanel) {
        val playerClock = panel === panels[1] && drawingPlayer.progress > 0f
        // The pill lands in the clock's canvas and takes over as the card from then on.
        if (playerClock && drawingPlayer.progress >= PILL_LAND) return
        // The full clock-to-card morph in one motion: the ink gathers and blooms straight
        // into the canvas, skipping the clock's usual pause as a held orb.
        val clockTransfer = if (playerClock) playerClockTransfer(drawingPlayer.progress) else panel.clockTransfer
        if (drawPanelAsset(panel)) return
        val patchedHost = panel.musicHost && panel === panels[0] && panel.musicX >= (panel.left+panel.right)*.5f &&
            !(drawingPausedMusic.visible && drawingPausedMusic.connected) && drawPanelAsset(panel, hostBase = true)
        val cachedPlayer = if (waveTexReady) when {
            playerClock -> if (debugGeneralPlayerClock) cachedPlayerClockProgram else cachedPlayerClockFastProgram
            panel === panels[0] -> if (panel.musicHost) cachedPlayerJoinProgram else cachedPlayerProgram
            else -> null
        }?.takeIf { it.id != 0 } else null
        val pureGlyph = panel === panels[1] && panel.flatness == 1f && panel.maskAmount == 1f &&
            panel.inputProgress == 0f && panel.widgetTransfer < 0f && clockTransfer < 0f &&
            panel.flow == 0f && !panel.musicHost && !playerClock
        // The distance field is built off-thread on first launch. An empty mask is
        // not a clock: wait for its real contour instead of flashing a fallback lens.
        if (pureGlyph && currentMask == null) return
        val fixedPanel = (panel === panels[0] || panel === panels[2]) &&
            drawingPlayer.progress == 0f && !panel.musicHost && waveAmount(panel) <= 0f &&
            panel.flatness == 0f && panel.maskAmount == 0f && panel.flow == 0f &&
            panel.inputProgress == 0f && panel.widgetTransfer < 0f && clockTransfer < 0f
        val inputGlass = panel === panels[1] && panel.inputProgress > 0f &&
            !panel.musicHost && panel.widgetTransfer < 0f && clockTransfer < 0f
        val program = (when {
            isPlayerControl(panel) -> playerControlProgram
            optimized() && pureGlyph -> plainClockProgram?.takeIf { it.id != 0 }
            optimized() && fixedPanel -> fixedPanelProgram?.takeIf { it.id != 0 }
            optimized() && inputGlass -> inputGlassProgram?.takeIf { it.id != 0 }
            drawingBrowse != null && panel === panels[5] -> browseSidebarProgram
            drawingBrowse != null && panel === panels[4] -> browseProgram
            panel === panels[2] && panel.musicHost -> dockDropProgram
            panel === panels[CONTINUE_PANEL] && !panel.musicHost && panel.widgetTransfer < 0f -> continueProgram?.takeIf { it.id != 0 }
            else -> null
        }) ?: cachedPlayer ?: if (panel.musicHost) musicProgram else if (panel === panels[3] || panel === panels[PAUSED_MUSIC_PANEL]) musicBeadProgram else if (panel.widgetTransfer >= 0f) {
            if (panel.inputProgress >= .999f || panel.widgetTransfer >= .16f) widgetProgram else combinedProgram
        } else if (clockTransfer >= 0f) clockProgram else glassProgram
        if (program == null) return
        if (program.id == 0 || panel.right <= panel.left || panel.bottom <= panel.top) return
        val sx = if (windowWidth > 0) surfaceWidth.toFloat() / windowWidth else 1f
        val sy = if (windowHeight > 0) surfaceHeight.toFloat() / windowHeight else 1f
        val left = panel.left * sx; val top = panel.top * sy
        val right = (panel.right + panel.recoilRight) * sx; val bottom = panel.bottom * sy
        val trailL = panel.trailLeft * sx; val trailT = panel.trailTop * sy
        val trailR = panel.trailRight * sx; val trailB = panel.trailBottom * sy
        val flow = panel.flow * sx
        val inputs = panel.inputProgress > 0f
        val inputScale = displayDensity * sx
        val inputCentreY = (top + bottom) / 2f + panel.inputOffsetY * sy
        val inputPad = if (inputs) 40f * inputScale * kotlin.math.sin(panel.inputProgress * Math.PI).toFloat() else 0f
        val pad = 2f + flow + inputPad
        // Static panels have no trail. Including their zero-initialized trail bounds
        // previously stretched the dock's draw quad across almost the entire screen.
        val hasTrail = flow > 0f && trailR > trailL && trailB > trailT
        var unionL = (if (hasTrail) min(left, trailL) else if (inputs) min(left, (left + right) / 2f - 254f * inputScale) else left) - pad
        var unionT = (if (hasTrail) min(top, trailT) else if (inputs) min(top, inputCentreY - 64f * inputScale) else top) - pad
        var unionR = (if (hasTrail) max(right, trailR) else if (inputs) max(right, (left + right) / 2f + 254f * inputScale) else right) + pad
        var unionB = (if (hasTrail) max(bottom, trailB) else if (inputs) max(bottom, inputCentreY + 64f * inputScale) else bottom) + pad
        if (panel.musicHost) {
            val join = panel.musicJoin * sx + 3f
            unionL = if (patchedHost) max(unionL, right - (bottom - top) * 1.2f - join)
                else min(unionL, (panel.musicX - panel.musicHalfWidth) * sx - join)
            unionR = max(unionR, (panel.musicX + panel.musicHalfWidth) * sx + join)
            unionT = min(unionT, (panel.musicY - panel.musicHalfHeight) * sy - join)
            unionB = max(unionB, (panel.musicY + panel.musicHalfHeight) * sy + join)
            for (e in 0..1) {
                val o = e * 4
                if (panel.musicExtra[o + 2] <= 0f) continue
                unionL = min(unionL, (panel.musicExtra[o] - panel.musicExtra[o + 2]) * sx - join)
                unionR = max(unionR, (panel.musicExtra[o] + panel.musicExtra[o + 2]) * sx + join)
                unionT = min(unionT, (panel.musicExtra[o + 1] - panel.musicExtra[o + 3]) * sy - join)
                unionB = max(unionB, (panel.musicExtra[o + 1] + panel.musicExtra[o + 3]) * sy + join)
            }
        }
        if (panel === panels[3]) for (e in 0..1) {
            val o = e * 4
            if (panel.musicExtra[o + 2] <= 0f) continue
            val extraPad = panel.musicJoin * sx + 3f
            unionL = min(unionL, (panel.musicExtra[o] - panel.musicExtra[o + 2]) * sx - extraPad)
            unionR = max(unionR, (panel.musicExtra[o] + panel.musicExtra[o + 2]) * sx + extraPad)
            unionT = min(unionT, (panel.musicExtra[o + 1] - panel.musicExtra[o + 3]) * sy - extraPad)
            unionB = max(unionB, (panel.musicExtra[o + 1] + panel.musicExtra[o + 3]) * sy + extraPad)
        }
        var clockSinkX = (left + right) * .5f
        var clockSinkY = (top + bottom) * .5f
        val field = currentMask
        if (panel.flatness > .5f) {
            if (inputs && previousInputProgress <= 0f) inputState.beginTransition()
            previousInputProgress = panel.inputProgress
        }
        if (inputs) {
            inputState.update(panel.inputProgress, (left + right) * .5f, (top + bottom) * .5f,
                190f * inputScale, 64f * inputScale, panel.inputOffsetY * sy, sx,
                max(1f, (maskRight - maskLeft) * sx), max(1f, (maskBottom - maskTop) * sy),
                field?.anchors ?: fallbackAnchors, field?.groups ?: fallbackGroups,
                field?.inkBounds ?: fallbackInkBounds)
        }
        if (inputs && field != null && (panel.maskAmount >= 0.999f || panel.inputProgress >= 0.22f)) {
            unionL = inputState.left; unionT = inputState.top
            unionR = inputState.right; unionB = inputState.bottom
        }
        if (panel.flatness > .5f) {
            if (panel.widgetTransfer >= 0f) {
                if (previousWidgetTransfer < 0f) widgetState.begin()
                widgetState.update(panel.widgetTransfer, (left + right) * .5f, (top + bottom) * .5f,
                    190f * inputScale, 64f * inputScale, panel.inputOffsetY * sy, inputScale,
                    (right - left) * .5f, (bottom - top) * .5f)
                if (panel.inputProgress >= .999f || panel.widgetTransfer >= .16f) {
                    unionL = widgetState.left; unionR = widgetState.right
                    unionT = widgetState.top; unionB = widgetState.bottom
                } else {
                    unionL = min(unionL, widgetState.left); unionR = max(unionR, widgetState.right)
                    unionT = min(unionT, widgetState.top); unionB = max(unionB, widgetState.bottom)
                }
            }
            previousWidgetTransfer = panel.widgetTransfer
        }
        if (panel.flatness > .5f) {
            if (clockTransfer >= 0f) {
                if (previousClockTransfer < 0f) { clockState.begin(); clockFlow.beginTransition() }
                val cx = (left + right) * .5f; val cy = (top + bottom) * .5f
                val mw = max(1f, (maskRight - maskLeft) * sx)
                val mh = max(1f, (maskBottom - maskTop) * sy)
                clockState.update(clockTransfer, cx, cy, (right - left) * .5f,
                    (bottom - top) * .5f, panel.cornerRadius * sx, inputScale)
                if (playerClock) {
                    // Collapse into the large player's canvas, not the clock's own card,
                    // stopping a small gap below the pill, which then joins it.
                    val p = drawingPlayer
                    val canvasTop = p.bottom + CANVAS_GAP * displayDensity
                    clockSinkX = (p.expandedLeft + p.expandedRight) * .5f * sx
                    clockSinkY = (canvasTop + p.expandedBottom) * .5f * sy
                    clockState.update(clockTransfer, clockSinkX, clockSinkY,
                        (p.expandedRight - p.expandedLeft) * .5f * sx, (p.expandedBottom - canvasTop) * .5f * sy,
                        PLAYER_CORNER * displayDensity * sx, inputScale)
                    // One motion: the body is card-shaped from the start and grows as the
                    // ink arrives, rather than gathering into an orb and then blooming.
                    playerCanvasHalf(p, canvasScratch)
                    clockState.core[0] = canvasScratch[0] * sx
                    clockState.core[1] = canvasScratch[1] * sy
                    clockState.core[2] = min(PLAYER_CORNER * displayDensity * sx, min(clockState.core[0], clockState.core[1]))
                    // Each digit group pours into its own part of the card, so it fills
                    // across its width instead of everything meeting at one point.
                    for (i in 0..2) {
                        clockState.targets[i * 4] = clockSinkX + (i - 1) * clockState.core[0] * .55f
                        clockState.targets[i * 4 + 1] = clockSinkY - clockState.core[1] * .15f
                        clockState.targets[i * 4 + 2] = min(clockState.core[0], clockState.core[1]) * .5f
                    }
                }
                clockFlow.update((clockTransfer / ClockWidgetState.GATHER_END).coerceIn(0f, 1f), cx, cy, 190f * inputScale, 64f * inputScale,
                    0f, sx, mw, mh, field?.anchors ?: fallbackAnchors,
                    field?.groups ?: fallbackGroups, field?.inkBounds ?: fallbackInkBounds, clockState.targets)
                val corePad = clockState.core[3] + 4f
                unionL = min(clockFlow.left, cx - clockState.core[0] - corePad)
                unionR = max(clockFlow.right, cx + clockState.core[0] + corePad)
                unionT = min(clockFlow.top, cy - clockState.core[1] - corePad)
                unionB = max(clockFlow.bottom, cy + clockState.core[1] + corePad)
                if (playerClock) {
                    unionL = min(clockFlow.left, clockSinkX - clockState.core[0] - corePad)
                    unionR = max(clockFlow.right, clockSinkX + clockState.core[0] + corePad)
                    unionT = min(clockFlow.top, clockSinkY - clockState.core[1] - corePad)
                    unionB = max(clockFlow.bottom, clockSinkY + clockState.core[1] + corePad)
                    if (clockTransfer >= ClockWidgetState.GATHER_END) {
                        unionL = clockSinkX - clockState.core[0] - corePad
                        unionR = clockSinkX + clockState.core[0] + corePad
                        unionT = clockSinkY - clockState.core[1] - corePad
                        unionB = clockSinkY + clockState.core[1] + corePad
                    }
                }
            }
            previousClockTransfer = clockTransfer
        }
        if (optimized() && pureGlyph && field != null) {
            val ink = field.inkBounds
            val mw = maskRight-maskLeft; val mh = maskBottom-maskTop
            val guardX = max(12f*sx, 12f*sx*mw/field.distance.width)
            val guardY = max(12f*sy, 12f*sy*mh/field.distance.height)
            // The existing glyph shader centres its mask on the panel, not on uMaskRect.xy.
            val cx = (left+right)*.5f; val cy = (top+bottom)*.5f
            unionL = max(unionL,cx+(ink[0]-.5f)*mw*sx-guardX)
            unionT = max(unionT,cy+(ink[1]-.5f)*mh*sy-guardY)
            unionR = min(unionR,cx+(ink[2]-.5f)*mw*sx+guardX)
            unionB = min(unionB,cy+(ink[3]-.5f)*mh*sy+guardY)
        }
        program.use()
        GLES20.glUniform1f(program.u("uPanelVisibility"), panel.opacity)
        GLES20.glUniform2f(program.u("uRasterScale"), rasterX, rasterY)
        GLES20.glUniform2f(program.u("uRasterOrigin"), rasterOriginX, rasterOriginY)
        setWaveUniforms(program, panel)
        if(panel === panels[0] || panel === panels[3] || panel === panels[PAUSED_MUSIC_PANEL]) {
            val paused = drawingPausedMusic
            val pausedLight = paused.visible && (panel === panels[PAUSED_MUSIC_PANEL] ||
                (panel === panels[0] && paused.connected))
            GLES20.glUniform1f(program.u("uPausedGlow"), if(pausedLight)paused.glow else 0f)
            GLES20.glUniform1f(program.u("uPausedTime"), pausedLightTime)
            GLES20.glUniform1f(program.u("uPausedSquish"),if(pausedLight)paused.squish else 0f)
            val homeBead = panel === panels[0] && panel.musicHost && panel.musicX > (panel.left + panel.right) * .5f
            GLES20.glUniform1f(program.u("uHomeBead"), if (homeBead) 1f else 0f)
            GLES20.glUniform1f(program.u("uHomeSquish"), if (homeBead) drawingHomeSquish else 0f)
            if(pausedLight) {
                GLES20.glUniform4f(program.u("uPausedDrop"),paused.x*sx,(paused.y-homeShift)*sy,paused.rx*sx,paused.ry*sy)
                fun pausedColor(name:String,color:Int) { GLES20.glUniform3f(program.u(name),
                    android.graphics.Color.red(color)/255f,android.graphics.Color.green(color)/255f,android.graphics.Color.blue(color)/255f) }
                pausedColor("uPausedPrimary",paused.primary);pausedColor("uPausedSecondary",paused.secondary);pausedColor("uPausedTertiary",paused.tertiary)
            }
        }
        GLES20.glUniform1f(program.u("uWaveTexOn"), if ((panel === panels[0] || playerClock) && waveTexReady) 1f else 0f)
        GLES20.glUniform1f(program.u("uWaveReveal"),
            if (panel === panels[0] && drawingPlayer.progress <= 0f && waveReveal < NO_REVEAL_LIMIT) waveReveal * sx else NO_REVEAL_LIMIT)
        if (panel.musicHost || panel === panels[3] || panel === panels[PAUSED_MUSIC_PANEL]) {
            GLES20.glUniform4f(program.u("uMusicDrop"), panel.musicX * sx, panel.musicY * sy,
                panel.musicHalfWidth * sx, panel.musicHalfHeight * sy)
            GLES20.glUniform1f(program.u("uMusicJoin"), panel.musicJoin * sx)
            for (e in 0..1) {
                val o = e * 4
                extraScratch[o] = panel.musicExtra[o] * sx; extraScratch[o + 1] = panel.musicExtra[o + 1] * sy
                extraScratch[o + 2] = panel.musicExtra[o + 2] * sx; extraScratch[o + 3] = panel.musicExtra[o + 3] * sy
            }
            GLES20.glUniform4fv(program.u("uMusicExtra"), 2, extraScratch, 0)
            if (panel === panels[3] || panel === panels[PAUSED_MUSIC_PANEL]) GLES20.glUniform2f(program.u("uNavigationJoin"),
                if(panel === panels[3])navigationMotion.join[0] * displayDensity * sx else 0f,
                if(panel === panels[3])navigationMotion.join[1] * displayDensity * sx else 0f)
        }
        GLES20.glUniform4f(program.u("uTransfer"), panel.widgetTransfer,
            widgetState.parameters[1], widgetState.parameters[2], widgetState.parameters[3])
        if (panel.widgetTransfer >= 0f) {
            GLES20.glUniform4fv(program.u("uMergeDrops[0]"), 3, widgetState.drops, 0)
            GLES20.glUniform4fv(program.u("uMergeModes[0]"), 3, widgetState.modes, 0)
        }
        GLES20.glUniform2f(program.u("uClockSink"), clockSinkX, clockSinkY)
        GLES20.glUniform1f(program.u("uClockPoolBox"), if (playerClock) 1f else 0f)
        GLES20.glUniform1f(program.u("uClockProgress"), clockTransfer)
        if (clockTransfer >= 0f) GLES20.glUniform4fv(program.u("uClockCore"), 1, clockState.core, 0)
        bindQuad(program, unionL / surfaceWidth * 2f - 1f,
            1f - unionB / surfaceHeight * 2f, unionR / surfaceWidth * 2f - 1f,
            1f - unionT / surfaceHeight * 2f)
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES20.glUniform4fv(program.u("uCrop"), 1, crop, 0)
        GLES20.glUniform4f(program.u("uRect"), left, top, right, bottom)
        waveRect(panel, sx, sy)
        GLES20.glUniform4f(program.u("uWaveRect"), waveRectScratch[0], waveRectScratch[1], waveRectScratch[2], waveRectScratch[3])
        GLES20.glUniform2f(program.u("uShape"), panel.cornerRadius * sx, panel.flatness)
        GLES20.glUniform4f(program.u("uTrail"), trailL, trailT, trailR, trailB)
        GLES20.glUniform1f(program.u("uFlow"), flow)
        GLES20.glUniform4f(program.u("uInputs"), if (clockTransfer >= 0f) clockTransfer else panel.inputProgress, 190f * inputScale, 64f * inputScale, panel.inputOffsetY * sy)
        if (inputs || clockTransfer >= 0f) {
            val liquid = if (clockTransfer >= 0f) clockFlow else inputState
            // Motion is constant across this frame: upload it once, rather than
            // recalculating trigonometry and stream geometry in every fragment.
            GLES20.glUniform4fv(program.u("uInputShape"), 1, liquid.shape, 0)
            GLES20.glUniform4fv(program.u("uInputReceivers[0]"), 3, liquid.receivers, 0)
            GLES20.glUniform4fv(program.u("uInputStreams[0]"), 3, liquid.streams, 0)
            GLES20.glUniform4fv(program.u("uInputModes[0]"), 3, liquid.modes, 0)
            GLES20.glUniform4fv(program.u("uInputBounds[0]"), 3, liquid.bounds, 0)
        }
        GLES20.glUniform4fv(program.u("uClockGroups"), 1, currentMask?.groups ?: fallbackGroups, 0)
        GLES20.glUniform2fv(program.u("uClockAnchors"), 3, currentMask?.anchors ?: fallbackAnchors, 0)
        val join = if (drawingPlayer.progress > 0f && (panel === panels[0] || playerClock)) playerJoin(drawingPlayer.progress) else 0f
        GLES20.glUniform1f(program.u("uPlayerJoin"), join)
        val player = drawingPlayer
        GLES20.glUniform4f(program.u("uPlayerOptics"),
            (player.expandedLeft + player.expandedRight) * .5f * sx,
            (player.expandedTop + player.expandedBottom) * .5f * sy,
            (player.expandedRight - player.expandedLeft) * .5f * sx,
            (player.expandedBottom - player.expandedTop) * .5f * sy)
        GLES20.glUniform1f(program.u("uClockMaterial"),
            if (panel === panels[0] || panel === panels[2] || panel === panels[4] || panel === panels[5] ||
                panel === panels[CONTINUE_PANEL] || isPlayerControl(panel) || playerClock) 1f else 0f)
        GLES20.glUniform1f(program.u("uMaskAmount"), panel.maskAmount)
        GLES20.glUniform1f(program.u("uDriftScale"), sx)
        GLES20.glUniform1f(program.u("uSlab"), when {
            drawingBrowse != null && panel === panels[4] -> BROWSE_SLAB_BEND * sx * displayDensity
            panel === panels[CONTINUE_PANEL] -> CONTINUE_SLAB_BEND * sx * displayDensity
            else -> 0f
        })
        GLES20.glUniform1f(program.u("uMaskRange"), ClockDistanceField.RANGE_PX * sx)
        // A rounded rectangle's nearest-edge normal changes along its inner diagonals.
        // End the Continue card's optical shoulder before that medial axis is reached.
        val refractionDepth = when {
            panel === panels[CONTINUE_PANEL] -> max(1f, panel.cornerRadius * sx * .90f)
            drawingBrowse != null && panel === panels[4] -> min(BROWSE_REFRACTION_DEPTH * sx, panel.cornerRadius * sx)
            else -> 0f
        }
        GLES20.glUniform1f(program.u("uRefractionDepth"), refractionDepth)
        GLES20.glUniform1f(program.u("uClockStrokeRadius"), clockOpticalDepth(sx))
        GLES20.glUniform4f(program.u("uMaskRect"), maskLeft * sx, maskTop * sy,
            (maskRight - maskLeft) * sx, (maskBottom - maskTop) * sy)
        if (drawingBrowse != null &&
            !(com.carter.glasslauncher.BuildConfig.DEBUG && debugOriginalBrowse) &&
            (panel === panels[4] || panel === panels[5]) &&
            drawBrowseCore(panel, left, top, right, bottom,
                (if (refractionDepth > 0f) refractionDepth else clockOpticalDepth(sx)), sx)) return
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Split the opaque, optically flat interior from the unchanged live bevel. */
    private fun drawBrowseCore(panel: GlassPanel, left: Float, top: Float,
        right: Float, bottom: Float, stroke: Float, sx: Float): Boolean {
        val core = (if (panel === panels[5]) sidebarCoreProgram else browseCoreProgram) ?: return false
        if (core.id == 0) return false
        val guard = browseCoreGuard(stroke, sx, panel.cornerRadius * sx)
        val targetW = kotlin.math.round(surfaceWidth * rasterX).toInt()
        val targetH = kotlin.math.round(surfaceHeight * rasterY).toInt()
        val l = ceil((left + guard) * rasterX).toInt().coerceIn(0, targetW)
        val r = floor((right - guard) * rasterX).toInt().coerceIn(0, targetW)
        val t = ceil((top + guard) * rasterY).toInt().coerceIn(0, targetH)
        val b = floor((bottom - guard) * rasterY).toInt().coerceIn(0, targetH)
        if (r <= l || b <= t) return false
        // Integer scissor boundaries tile the raster exactly: no seam, overlap or hole.
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        fun edgeStrip(x:Int,y:Int,w:Int,h:Int) {
            if (w <= 0 || h <= 0) return
            GLES20.glScissor(x,y,w,h)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4)
        }
        edgeStrip(0,0,targetW,targetH-b)
        edgeStrip(0,targetH-t,targetW,t)
        edgeStrip(0,targetH-b,l,b-t)
        edgeStrip(r,targetH-b,targetW-r,b-t)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        core.use()
        GLES20.glUniform1f(core.u("uAdaptiveContrast"), if (debugDisableAdaptiveContrast) 0f else 1f)
        GLES20.glUniform1f(core.u("uFineLod"), fineLod(panel))
        GLES20.glUniform1f(core.u("uNeutralLift"), .035f)
        GLES20.glUniform1i(core.u("uSharp"),0);GLES20.glUniform1i(core.u("uBlur"),1)
        GLES20.glUniform2f(core.u("uScreen"),surfaceWidth.toFloat(),surfaceHeight.toFloat())
        GLES20.glUniform4fv(core.u("uCrop"),1,crop,0)
        GLES20.glUniform4f(core.u("uRect"),left,top,right,bottom)
        GLES20.glUniform2f(core.u("uRasterScale"),rasterX,rasterY)
        GLES20.glUniform1f(core.u("uSlab"), if (panel === panels[5]) 0f else BROWSE_SLAB_BEND * sx * displayDensity)
        bindQuad(core,l.toFloat()/targetW*2f-1f,1f-b.toFloat()/targetH*2f,
            r.toFloat()/targetW*2f-1f,1f-t.toFloat()/targetH*2f)
        GLES20.glDisable(GLES20.GL_BLEND)
        val sidebar = panels[5]
        if (drawingMovingBrowse && panel === panels[4] && sidebar.opacity == 1f &&
            (browseSidebarProgram?.id ?: 0) != 0 && (sidebarCoreProgram?.id ?: 0) != 0) {
            // The sidebar is drawn immediately after the sheet in this motion pass.
            // Its solid core replaces these pixels without sampling the sheet.
            val sy = if (windowHeight > 0) surfaceHeight.toFloat() / windowHeight else 1f
            val inset = browseCoreGuard(clockOpticalDepth(sx), sx, sidebar.cornerRadius * sx)
            val hiddenL = max(l, ceil((sidebar.left * sx + inset) * rasterX).toInt())
            val hiddenR = min(r, floor((sidebar.right * sx - inset) * rasterX).toInt())
            val hiddenT = max(t, ceil((sidebar.top * sy + inset) * rasterY).toInt())
            val hiddenB = min(b, floor((sidebar.bottom * sy - inset) * rasterY).toInt())
            if (hiddenL < hiddenR && hiddenT < hiddenB) {
                GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
                edgeStrip(l, targetH - b, r - l, b - hiddenB)
                edgeStrip(l, targetH - hiddenT, r - l, hiddenT - t)
                edgeStrip(l, targetH - hiddenB, hiddenL - l, hiddenB - hiddenT)
                edgeStrip(hiddenR, targetH - hiddenB, r - hiddenR, hiddenB - hiddenT)
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            } else GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } else GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glEnable(GLES20.GL_BLEND)
        return true
    }

    private fun browseCoreGuard(stroke: Float, sx: Float, radius: Float): Float {
        val depth = max(max(stroke, 1f), 2f * sx) + 3f
        return max(depth, radius - (radius - depth) * .70710677f)
    }

    private fun bindQuad(program: Program, left: Float, bottom: Float, right: Float, top: Float) {
        vertices[0] = left; vertices[1] = bottom
        vertices[2] = right; vertices[3] = bottom
        vertices[4] = left; vertices[5] = top
        vertices[6] = right; vertices[7] = top
        quad.position(0); quad.put(vertices); quad.position(0)
        GLES20.glEnableVertexAttribArray(program.position)
        GLES20.glVertexAttribPointer(program.position, 2, GLES20.GL_FLOAT, false, 0, quad)
    }

    private fun bindTexture(unit: Int, texture: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
    }

    private fun uploadPendingTextures() {
        val nextAssets = pendingPanelAssets.getAndSet(null)
        val assets = nextAssets ?: if (navAssetTexture == 0 || dockAssetTexture == 0) currentPanelAssets else null
        if (assets != null) {
            navAssetTexture = upload(assets.nav, navAssetTexture)
            dockAssetTexture = upload(assets.dock, dockAssetTexture)
            if (currentPanelAssets !== assets) currentPanelAssets?.let { it.nav.recycle(); it.dock.recycle() }
            currentPanelAssets = assets
            textureGeneration++
            loggedAssets = 0
        }
        val nextMask = pendingMask.getAndSet(null)
        val field = nextMask ?: if (maskTexture == 0) currentMask else null
        if (field != null) {
            maskGeneration++
            val reuse = maskTexture != 0 && normalsTexture != 0 &&
                maskTextureWidth == field.distance.width && maskTextureHeight == field.distance.height &&
                field.normals.width == field.distance.width && field.normals.height == field.distance.height
            maskTexture = upload(field.distance, maskTexture, reuse)
            normalsTexture = upload(field.normals, normalsTexture, reuse)
            maskTextureWidth = field.distance.width; maskTextureHeight = field.distance.height
            Log.d("LauncherResume", "Clock texture storage reused=$reuse")
            currentMask = field
        }
        val nextWallpaper = pendingWallpaper.getAndSet(null)
        val wallpaper = nextWallpaper ?: if (sharpTexture == 0) currentWallpaper else null
        if (wallpaper != null) {
            textureGeneration++
            // Uploads reuse texture IDs, but a cached clock still contains the old wallpaper.
            // Re-shade into its existing storage instead of retaining stale refraction.
            clockSnapValid = false
            sharpTexture = upload(wallpaper.sharp, sharpTexture, liquidLevels = true)
            blurTexture = upload(wallpaper.blurred, blurTexture)
            textureWidth = wallpaper.sharp.width
            textureHeight = wallpaper.sharp.height
            currentWallpaper = wallpaper
        }
        // Startup can bake a clock layout before its first glyph mask arrives. Keep
        // that obsolete full-screen texture out of the otherwise lazy cache budget.
        if (assets != null || field != null || wallpaper != null) releaseStaleBackdrops()
    }

    private fun upload(texture: ClockDistanceField.Texture, existing: Int, reuse: Boolean): Int {
        textureId[0] = existing
        if (existing == 0) GLES20.glGenTextures(1, textureId, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        // Two bytes per pixel, including odd-width masks; restore GL's default alignment.
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        texture.pixels.rewind()
        if (reuse) GLES30.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, texture.width,
            texture.height, GLES30.GL_RG, GLES20.GL_UNSIGNED_BYTE, texture.pixels)
        else GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RG8, texture.width,
            texture.height, 0, GLES30.GL_RG, GLES20.GL_UNSIGNED_BYTE, texture.pixels)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        return textureId[0]
    }

    private fun upload(bitmap: Bitmap, existing: Int, liquidLevels: Boolean = false): Int {
        textureId[0] = existing
        if (existing == 0) GLES20.glGenTextures(1, textureId, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
            if (liquidLevels) GLES20.GL_LINEAR_MIPMAP_LINEAR else GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        // Built once per clock update. Averaging signed distances rounds corners;
        // it never blurs the full-resolution backdrop or the final glass rendering.
        if (liquidLevels) GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        return textureId[0]
    }

    companion object {
        const val MAX_PANELS = 8
        const val PAUSED_MUSIC_PANEL = 7
        private const val BROWSE_REFRACTION_DEPTH = 44f
        /** How far (dp) the entertainment sheet's slab bends the wallpaper at its rim; fades inward. */
        private const val BROWSE_SLAB_BEND = 45f
        /** The continue card's slab bend at its rim (dp); smaller glass, gentler bend. */
        private const val CONTINUE_SLAB_BEND = 14f
        private const val GL_TIME_ELAPSED_EXT = 0x88BF
        private const val GL_GPU_DISJOINT_EXT = 0x8FBB
        private const val GL_QUERY_COUNTER_BITS_EXT = 0x8864

        /** A zero-strength slab contributes exactly zero displacement. */
        private fun efficientSlabSource(source: String): String = if (source.contains("vec3(0.13, 0.15, 0.18), 0.28)"))
            source.replace("vec2 slabBend(vec2 local, vec2 halfSize, float strength) {",
                "vec2 slabBend(vec2 local, vec2 halfSize, float strength) {\n    if (strength == 0.0) return vec2(0.0);")
            else source
        /**
         * Resolution of the morphing glass during an input morph; the rest of the frame stays native.
         * Matches the old whole-frame motion target (960 wide): .55 and up miss frames on this GPU
         * (re-measured 2026-11-10: .6 put 51 of ~1350 morph frames over 20 ms, .5 put 1).
         */
        private const val INPUT_MOTION_SCALE = .5f
        /** The clock lifting for the continue card: a smaller motion, sharper at the same budget. */
        private const val ROOM_MOTION_SCALE = .6f
        // Offscreen widths for the page swipe: the costly early overlap with the clock, then the rest.
        private const val MOTION_OVERLAP_WIDTH = 960
        private const val MOTION_WIDTH = 1152
        /**
         * Repaint only the changed part of each frame (buffer age); see planRepaint. Off: on the
         * Fire TV (Mali-G52) it halves idle GPU time but leaves black bars along old repaint
         * rectangles after motion (checked 2026-11-10 with before/after screenshots). Not a tile
         * edge effect: snapping the scissor to 16 px tiles made whole regions black, so the
         * driver reports a buffer age but does not actually keep the older buffer's pixels.
         */
        private const val PARTIAL_REDRAW = false
        private const val REPAINT_FULL = 0
        private const val REPAINT_PART = 1
        private const val REPAINT_NONE = 2
        private const val REPAINT_HISTORY = 4
        private const val SIGNATURE_SIZE = 40
        private const val EGL_BUFFER_AGE = 0x313D
        /** The swipe keeps the wallpaper native and draws only its moving glass at motion resolution. */
        private const val SHARP_SWIPE_WALLPAPER = true
        private const val GPU_FRAMES = 4
        private const val GPU_MARKS = 1
        /** Lazy slots: home/card share one, browser another; keep room for other unique layouts. */
        private const val BACKDROP_SLOTS = 3
        private const val GEOMETRY_STRIDE = 7
        /** The continue-watching card that pulls up out of the dock. */
        const val CONTINUE_PANEL = 6
        private const val WAVE_DIV = 3f
        /** The resting player shades only its strip, so it affords a sharper wave. */
        private const val WAVE_DIV_REST = 2f
        const val NO_REVEAL_LIMIT = 1e9f
        private const val WAVE_UNIT = 5
        /** Opening progress where the clock has bloomed into the player's full canvas. */
        private const val CANVAS_FORMED = .58f
        /** The pill reaches down while the body is still filling out, and joins it as it forms. */
        private const val PILL_FALL = .20f
        private const val PILL_LAND = .58f
        /** Gap in dp between the pill and the clock's canvas before they join. */
        private const val CANVAS_GAP = 12f
        /** Corner radius in dp shared by the clock's canvas and the finished card. */
        private const val PLAYER_CORNER = 28f
        /** Inward bend support as a fraction of the full glass cross-section. */
        private const val BEND_FRACTION = 0.30f
        private const val BEND_HALF_FRACTION = 2f * BEND_FRACTION
        /** Distance in dp at which separate glass starts to bridge, like Apple's container spacing. */
        private const val GLASS_SPACING = 40f

        /** The three cover hues stay inside the same refractive surface during detach/morph. */
        private fun withPausedLight(source:String):String = source
            .replace("uniform vec4 uWave;", "uniform vec4 uWave;\nuniform vec4 uPausedDrop;\nuniform float uPausedGlow;\nuniform float uPausedTime;\nuniform float uPausedSquish;\nuniform vec3 uPausedPrimary,uPausedSecondary,uPausedTertiary;")
            .replace("    float frost = clamp(", """
    if (uPausedGlow > 0.0) {
        vec2 lightQ=(px-uPausedDrop.xy)/max(uPausedDrop.zw,vec2(1.0));
        // Alive, like liquid light held in the glass: the three artwork hues slowly turn
        // around the centre, each drifting on its own unhurried orbit, and the whole
        // volume breathes. Incommensurate rates so it never visibly loops.
        float t=uPausedTime;
        float turn=t*0.35;
        vec2 q=mat2(cos(turn),sin(turn),-sin(turn),cos(turn))*lightQ;
        vec2 a=q-vec2(-0.38,-0.18)-0.17*vec2(sin(t*0.91),cos(t*0.73));
        vec2 b=q-vec2(0.36,-0.04)-0.17*vec2(sin(t*0.79+2.1),cos(t*1.13+1.3));
        vec2 c=q-vec2(-0.02,0.40)-0.17*vec2(sin(t*1.07+4.0),cos(t*0.67+3.2));
        vec3 glow=uPausedPrimary*exp(-dot(a,a)*(2.0+0.35*sin(t*1.3)))
            +uPausedSecondary*exp(-dot(b,b)*(2.0+0.35*sin(t*1.1+1.7)))
            +uPausedTertiary*exp(-dot(c,c)*(2.0+0.35*sin(t*1.5+3.4)));
        float volume=exp(-dot(lightQ,lightQ)*0.75)*uPausedGlow*(1.0+0.10*sin(t*1.6));
        float exposure=max(screenShade(centre.y/uScreen.y),0.2);
        clearGlass=clearGlass*(1.0-volume*0.28)+glow*volume*0.62/exposure;
        blurred=blurred*(1.0-volume*0.28)+glow*volume*0.62/exposure;
    }
    float frost = clamp(""")

        private fun musicFragment(): String {
            var source = withPausedLight(standardFragment()).replace("uniform vec4 uInputShape;",
                "uniform vec4 uInputShape;\nuniform float uPlayerJoin;\nuniform vec4 uPlayerOptics;\nuniform vec4 uMusicDrop;\nuniform float uMusicJoin;\nuniform vec4 uMusicExtra[2];\nuniform float uHomeBead;\nuniform float uHomeSquish;")
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end, """
vec3 evaluateSurface(vec2 p) {
    vec2 centre = 0.5 * (uRect.xy + uRect.zw);
    vec2 halfSize = 0.5 * (uRect.zw - uRect.xy);
    float hostCorner = uShape.x * (p.y > centre.y ? 1.0 - uPlayerJoin : 1.0);
    vec3 host = roundedSurface(p - centre, halfSize, hostCorner);
    vec2 dropSize = max(uMusicDrop.zw, vec2(1.0));
    vec3 drop = circularCornerSurface(p - uMusicDrop.xy, dropSize, min(dropSize.x, dropSize.y));
    vec3 shape = liquidUnion(host, drop, max(uMusicJoin, 0.01));
    bool leftPull = uPausedGlow > 0.0 && uMusicDrop.x < centre.x;
    bool rightPull = uHomeBead > 0.5 && uMusicDrop.x > centre.x;
    if (leftPull || rightPull) {
        // The pill end holds on to the leaving bead (the paused ball on the left, Home
        // on the right): under neck tension it reaches toward the bead and thins, both
        // strongest at that end and easing out by 60% of the width. Worked in mirrored
        // coordinates so one profile serves both ends. The native selector mirrors it.
        float side = leftPull ? 1.0 : -1.0;
        float pull = leftPull ? uPausedSquish : uHomeSquish;
        vec2 hostPoint=p-centre;
        float lead=side*hostPoint.x;
        float start=-halfSize.x+halfSize.y*0.30;
        float span=max(halfSize.x*1.20-halfSize.y*0.30,1.0);
        float s=clamp((lead-start)/span,0.0,1.0);
        float w=1.0-s*s*(3.0-2.0*s);
        float dw=-6.0*s*(1.0-s)/span;
        float squeeze=pull*w;
        float grab=pull*(${PausedMusicMotion.GRAB}/${PausedMusicMotion.PEAK_SQUISH})*halfSize.y;
        float scale=max(1.0-squeeze,0.8);
        vec2 deformed=vec2(side*(lead+grab*w),(hostPoint.y-halfSize.y*squeeze*0.30)/scale);
        host=roundedSurface(deformed,halfSize,hostCorner);
        float dXdx=1.0+grab*dw;
        float dYdx=side*(hostPoint.y-halfSize.y*0.30)*pull*dw/(scale*scale);
        vec2 gradient=vec2(host.y*dXdx+host.z*dYdx,host.z/scale);
        float gradientLength=max(length(gradient),0.001);
        host=vec3(host.x/gradientLength,gradient/gradientLength);
        // One wide smooth union is the neck (Apple's container-spacing merge). Its
        // fillet may only curve inward: cap it at the taller shape's full height so
        // neither the pill end nor the bead ever swells.
        shape = liquidUnion(host, drop, max(uMusicJoin, 0.01));
        float slab = abs(p.y-uMusicDrop.y)-max(dropSize.y,halfSize.y);
        if (slab > shape.x) shape = vec3(slab, 0.0, sign(p.y-uMusicDrop.y));
    }
    for (int i = 0; i < 2; ++i) {
        vec4 extra = uMusicExtra[i];
        if (extra.z <= 0.5) continue;
        vec2 extraSize = max(extra.zw, vec2(1.0));
        shape = liquidUnion(shape, circularCornerSurface(p - extra.xy, extraSize, min(extraSize.x, extraSize.y)), max(uMusicJoin, 0.01));
    }
    return shape;
}
""")
            source = source.replace("    vec2 local = px - centre;", """
    float leadingDrop = uPausedGlow > 0.0 ? step(uMusicDrop.x, centre.x) : 0.0;
    float beadOptics = mix(smoothstep(uRect.z - 12.0 * uDriftScale, uRect.z + 12.0 * uDriftScale, px.x),
        1.0-smoothstep(uRect.x - 12.0*uDriftScale, uRect.x + 12.0*uDriftScale, px.x),leadingDrop);
    centre = mix(centre, uMusicDrop.xy, beadOptics);
    halfSize = mix(halfSize, max(uMusicDrop.zw, vec2(1.0)), beadOptics);
    centre = mix(centre, uPlayerOptics.xy, uPlayerJoin);
    halfSize = mix(halfSize, uPlayerOptics.zw, uPlayerJoin);
    vec2 local = px - centre;
""")
            // Specialize away clock/card branches instead of evaluating their uniform gates.
            return source.replace("uShape.y", "0.0")
                .replace("uniform float uClockMaterial;", "")
                .replace("uClockMaterial", "(1.0 - beadOptics * (1.0 - uPlayerJoin))")
        }

        private fun musicBeadFragment(): String {
            var source = withPausedLight(standardFragment()).replace("uniform vec4 uInputShape;",
                "uniform vec4 uInputShape;\nuniform vec2 uNavigationJoin;\nuniform vec4 uMusicExtra[2];")
                .replace("uShape.y", "0.0")
                .replace("uniform float uClockMaterial;", "").replace("uClockMaterial", "0.0")
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end, """
vec3 evaluateSurface(vec2 p) {
    vec3 shape = circularCornerSurface(p - 0.5 * (uRect.xy + uRect.zw), 0.5 * (uRect.zw - uRect.xy), uShape.x);
    for (int i = 0; i < 2; ++i) {
        vec4 extra = uMusicExtra[i];
        if (extra.z <= 0.5) continue;
        shape = liquidUnion(shape, circularCornerSurface(p - extra.xy, extra.zw, min(extra.z, extra.w)), uNavigationJoin[i]);
    }
    return shape;
}
""")
            source = source.replace("    vec2 local = px - centre;", """
    for (int i = 0; i < 2; ++i) {
        vec4 extra = uMusicExtra[i];
        if (extra.z > 0.5 && distance(px, extra.xy) < distance(px, centre)) {
            centre = extra.xy;
            halfSize = extra.zw;
        }
    }
    vec2 local = px - centre;
""")
            return source
        }
        // Separate linked programs let the TV's GPU eliminate unused clock/flow
        // branches and registers during the larger widget handoff.
        /** The music wave alone, evaluated at 1/WAVE_DIV resolution into a float texture. */
        private fun waveFragment(): String {
            val start = GLASS_FRAGMENT_SRC.indexOf("// Music ribbon material helpers.")
            val end = GLASS_FRAGMENT_SRC.indexOf("// Distance and analytic derivative travel together.", start)
            return "#version 300 es\nprecision highp float;\nout vec4 fragColor;\n" +
                "uniform vec4 uWave;\nuniform float uWaveHighs;\nuniform float uWaveMotion;\nuniform vec4 uWaveRect;\nuniform vec3 uWavePulse;\nuniform float uPlayerMaterial;\n" +
                "uniform vec3 uWaveColor, uWaveSecondary, uWaveTertiary;\nuniform vec4 uWaveAnchors[4];\nuniform vec2 uScreen;\nuniform float uWaveDiv;\nuniform vec2 uWaveOrigin;\n" +
                GLASS_FRAGMENT_SRC.substring(start, end) + WAVE_MAIN
        }

        private const val WAVE_MAIN = """
void main() {
    vec2 waveFrag = gl_FragCoord.xy + uWaveOrigin;
    vec2 px = vec2(waveFrag.x * uWaveDiv, uScreen.y - waveFrag.y * uWaveDiv);
    fragColor = siriWaveAt(px);
}
"""

        /** Strip unreachable wave code from panels that never emit it. */
        private fun withoutWave(source: String): String {
            val start = source.indexOf("    if (uWave.z > 0.0) {")
            val end = source.indexOf("    // Glass surface finish.", start)
            check(start >= 0 && end > start) { "Wave source markers missing" }
            return pruneWaveFunctions(source.removeRange(start, end))
        }

        /** This path always samples the already-rendered wave; retain its exact optics. */
        private fun cachedWave(source: String): String {
            val start = source.indexOf("        // Only one wave is evaluated:")
            val end = source.indexOf("        // While the selector glides out", start)
            val sampled = source.replaceRange(start, end,
                "        wave = texture(uWaveTex, (vec2(wavePoint.x, uScreen.y - wavePoint.y) / uScreen) * uWaveUv.xy + uWaveUv.zw);\n")
            return pruneWaveFunctions(sampled)
        }

        private fun pruneWaveFunctions(source: String): String = source.removeRange(
            source.indexOf("// Music ribbon material helpers."),
            source.indexOf("// Distance and analytic derivative travel together."))

        /** The dock and quiet navigation pill translate without morphing their silhouettes. */
        private fun fixedPanelFragment(source: String): String = withoutWave(source)
            .replace("uShape.y", "0.0")
            .replace("uInputs.x", "0.0")
            .replace("uniform float uFlow, uMaskAmount, uMaskRange;", "uniform float uMaskRange;")
            .replace("uFlow", "0.0")
            .replace("uMaskAmount", "0.0")
            .replace("uniform float uClockMaterial;", "")
            .replace("uClockMaterial", "1.0")
            .replace("uniform float uPlayerMaterial;", "")
            .replace("uPlayerMaterial", "0.0")

        /** Beyond the contour falloff, both glass coverage and shadow are exactly zero. */
        private fun trimOutsideContour(source: String): String {
            val contour = "    if (dist > -antialias) {\n        float edgeEnd = antialias + 0.5 * uDriftScale;"
            check(contour in source)
            return source.replace(contour, """
    float edgeEnd = antialias + 0.5 * uDriftScale;
    if (dist >= edgeEnd + 3.5 * uDriftScale) discard;
    if (dist > -antialias) {
""".trimEnd())
        }

        private fun standardFragment(): String {
            var source = GLASS_FRAGMENT_SRC
            val start = source.indexOf("vec3 inputWidgetSurface(")
            val end = source.indexOf("vec3 evaluateSurface(", start)
            source = source.removeRange(start, end)
                .replace("    if (uShape.y > 0.5 && uTransfer.x >= 0.0) return inputWidgetSurface(p, centre);\n", "")
            val optics = source.indexOf("    if (uShape.y > 0.5 && uTransfer.x >= 0.0) {")
            val existing = source.indexOf("    } else if (uShape.y > 0.5 && uInputs.x > 0.0) {", optics)
            source = source.replaceRange(optics, existing + "    } else ".length, "    ")
                .replace(" * (uTransfer.x < 0.0 ? 1.0 : 0.0)", "")
            return source
        }

        /** Browser lenses never use glyphs, input sections, trails or music. Keep
         * the exact material while letting the compiler eliminate those branches. */
        private const val SLAB_BEND_SRC = """
// Thick-slab refraction, as the Liquid Glass recreations model it: a convex squircle bezel
// y = (1 - (1 - x)^4)^(1/4) over the slab, each ray bent by Snell's law into glass (n = 1.5).
// The bend is strongest at the rim and steps down smoothly toward the middle, and it follows
// the outline: straight in from each side, sweeping around the rounded corners.
vec2 slabBend(vec2 local, vec2 halfSize, float strength) {
    vec2 inset = max(halfSize - abs(local), vec2(0.0));
    float bezel = $BEND_HALF_FRACTION * min(halfSize.x, halfSize.y);
    // Smooth nearest-edge distance and direction, so the corners blend without a crease.
    float k = 0.18 * bezel;
    vec2 w = exp(-(inset - min(inset.x, inset.y)) / k);
    float depth = min(inset.x, inset.y) - k * log(w.x + w.y);
    vec2 outward = normalize(sign(local) * w + 1e-6);
    float x = clamp(depth / bezel, 0.0, 1.0);
    float u = 1.0 - x;
    float u4 = u * u * u * u;
    float slope = u * u * u / pow(max(1.0 - u4, 1e-4), 0.75);
    float incidence = atan(slope);
    float refracted = asin(sin(incidence) / 1.5);
    // Normalised so the rim bends by exactly [strength]; zero where the slab is flat.
    float bend = tan(incidence - refracted) / 1.1180340;
    return -outward * bend * strength;
}
"""

        /** Adds the thick-slab bend (strength uniform uSlab) on top of a glass shader's rim lens. */
        private fun withSlab(source: String): String =
            source.replace("uniform vec2 uShape;", "uniform vec2 uShape;\nuniform float uSlab;\n" + SLAB_BEND_SRC)
                .replace("vec2 refracted = centre + local * warp + normal * lensPower * roundedBend;",
                    "vec2 refracted = centre + local * warp + normal * lensPower * roundedBend + slabBend(local, halfSize, uSlab);")

        private const val CLEAR_CONTRAST_GLSL = """
uniform float uAdaptiveContrast;
uniform float uNeutralLift;
float neutralDiffusionLift(vec3 backdrop) {
    float chroma = max(max(backdrop.r, backdrop.g), backdrop.b)
        - min(min(backdrop.r, backdrop.g), backdrop.b);
    return uNeutralLift * (1.0 - smoothstep(0.08, 0.28, chroma));
}
float clearContrastGain(vec3 backdrop) {
    // The existing broad blur supplies a stable local brightness estimate. Only
    // bright highlights are compressed; no opacity, frost, or new texture pass.
    float luminance = dot(backdrop, vec3(0.2126, 0.7152, 0.0722));
    // Clear glass should not turn a light grey backdrop into a smoked panel.
    // Reserve the small compression for near-white highlights.
    return 1.0 - smoothstep(0.90, 0.99, luminance) * 0.06 * uAdaptiveContrast;
}
"""

        private fun browseCoreFragment(sidebar: Boolean): String {
            if (sidebar) return frostSidebarFragment(core = true)
            val color = "mix(clearGlass, blurred, 0.24)"
            return """#version 300 es
precision highp float;
$CLEAR_CONTRAST_GLSL
out vec4 fragColor;
uniform sampler2D uSharp, uBlur;
uniform float uFineLod;
uniform vec2 uScreen;
uniform vec4 uCrop, uRect;
uniform vec2 uRasterScale;
// x: width of the rim band the full glass shader owns (px); y: inner lens strength.
uniform float uSlab;
// Thick-slab refraction, as the Liquid Glass recreations model it: a convex squircle bezel
// y = (1 - (1 - x)^4)^(1/4) over the slab, each ray bent by Snell's law into glass (n = 1.5).
// The bend is strongest at the rim and steps down smoothly toward the middle, and it follows
// the outline: straight in from each side, sweeping around the rounded corners.
vec2 slabBend(vec2 local, vec2 halfSize, float strength) {
    vec2 inset = max(halfSize - abs(local), vec2(0.0));
    float bezel = $BEND_HALF_FRACTION * min(halfSize.x, halfSize.y);
    // Smooth nearest-edge distance and direction, so the corners blend without a crease.
    float k = 0.18 * bezel;
    vec2 w = exp(-(inset - min(inset.x, inset.y)) / k);
    float depth = min(inset.x, inset.y) - k * log(w.x + w.y);
    vec2 outward = normalize(sign(local) * w + 1e-6);
    float x = clamp(depth / bezel, 0.0, 1.0);
    float u = 1.0 - x;
    float u4 = u * u * u * u;
    float slope = u * u * u / pow(max(1.0 - u4, 1e-4), 0.75);
    float incidence = atan(slope);
    float refracted = asin(sin(incidence) / 1.5);
    // Normalised so the rim bends by exactly [strength]; zero where the slab is flat.
    float bend = tan(incidence - refracted) / 1.1180340;
    return -outward * bend * strength;
}
// Keep the wallpaper and glass at their natural exposure across the screen.
float screenShade(float y) { return 1.0; }
void main() {
    vec2 px = vec2(gl_FragCoord.x / uRasterScale.x, uScreen.y - gl_FragCoord.y / uRasterScale.y);
    vec2 centre = 0.5 * (uRect.xy + uRect.zw);
    vec2 halfSize = 0.5 * (uRect.zw - uRect.xy);
    vec2 local = px - centre;
    vec2 nd = local / halfSize;
    float warp = 1.0;
    vec2 swell = slabBend(local, halfSize, uSlab);
    vec2 uv = (centre + local * warp + swell - uCrop.xy) / uCrop.zw;
    vec3 clearGlass = textureLod(uSharp, uv, uFineLod).rgb;
    // Faint spectral split, strongest where the slab bends the most.
    vec2 prism = swell * 0.04 / uCrop.zw;
    clearGlass.r = textureLod(uSharp, uv + prism, uFineLod).r;
    clearGlass.b = textureLod(uSharp, uv - prism, uFineLod).b;
    vec3 blurred = texture(uBlur, uv).rgb;
    float contrastGain = clearContrastGain(blurred);
    clearGlass *= contrastGain;
    blurred *= contrastGain;
    // Restrained neutral diffusion restores the pale interior seen in the clear
    // reference without washing out saturated content. Apply before music emission.
    float neutralDiffusion = neutralDiffusionLift(clearGlass);
    clearGlass += vec3(neutralDiffusion);
    blurred += vec3(neutralDiffusion);
    vec3 color = $color;
    color = mix(color, vec3(0.96, 0.98, 1.0), 0.012);
    fragColor = vec4(color * screenShade(centre.y / uScreen.y), 1.0);
}
"""
        }

        private fun browseFragment(sidebar: Boolean = false): String {
            if (sidebar) return frostSidebarFragment(core = false)
            var source = withoutWave(standardFragment())
                .replace("uShape.y", "0.0")
                .replace("uniform float uClockMaterial;", "").replace("uClockMaterial", "1.0")
                .replace("uniform float uPlayerMaterial;", "").replace("uPlayerMaterial", "1.0")
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end, """
vec3 evaluateSurface(vec2 p) {
    return roundedSurface(p - 0.5 * (uRect.xy + uRect.zw),
        0.5 * (uRect.zw - uRect.xy), uShape.x);
}
""")
            // The sheet's flat interior is browseCoreFragment, which carries white text
            // and has no lift. Keep the rim band at the same exposure so the two meet
            // without a seam.
            source = source.replace("    vec3 lift = vec3(0.06 + 0.045 * backdropLight);\n",
                "    vec3 lift = vec3(0.0);\n")
            source = withSlab(source)
            return source
        }

        /** A single aligned frosted material, including its rounded boundary. No lens. */
        private fun frostSidebarFragment(core: Boolean): String {
            val coverage = if (core) "float cover = 1.0;" else """
    float radius = min(uShape.x, min(halfSize.x, halfSize.y));
    vec2 q = abs(local) - halfSize + radius;
    vec2 outside = max(q, vec2(0.0));
    float dist = min(max(q.x, q.y), 0.0) + length(outside) - radius;
    if (outside.x > 0.0 && outside.y > 0.0) {
        vec2 unit = outside / max(radius, 1.0);
        vec2 powers = pow(unit, vec2(2.35));
        float norm = pow(powers.x + powers.y, 1.0 / 2.35);
        vec2 derivative = pow(unit / max(norm, 0.0001), vec2(1.35));
        dist = (norm * radius - radius) / max(length(derivative), 0.0001);
    }
    float antialias = clamp(fwidth(dist) * 0.75, 0.85, max(0.85, 2.0 * uDriftScale));
    float cover = 1.0 - smoothstep(-antialias, antialias + 0.5 * uDriftScale, dist);
    // The same outer shade as the other glass: a one-pixel core blurring away.
    float contour = 0.0;
    if (dist > -antialias) {
        float edgeEnd = antialias + 0.5 * uDriftScale;
        float shadeOut = max(dist - edgeEnd + 0.9 * uDriftScale, 0.0) / uDriftScale;
        contour = (0.75 * exp(-shadeOut / 0.35) + 0.25 * exp(-shadeOut / 1.6))
            * (1.0 - smoothstep(edgeEnd + 2.0 * uDriftScale, edgeEnd + 3.5 * uDriftScale, dist));
        contour *= mix(0.24, 0.18, dot(textureLod(uBlur, (px - uCrop.xy) / uCrop.zw, 0.0).rgb, vec3(0.2126, 0.7152, 0.0722)));
    }
    if (cover <= 0.0) {
        if (contour <= 0.0) discard;
        fragColor = vec4(0.0, 0.0, 0.0, contour * uPanelVisibility);
        return;
    }
"""
            val origin = if (core) "gl_FragCoord.xy" else "gl_FragCoord.xy + uRasterOrigin"
            val alpha = if (core) "1.0" else "(1.0 - (1.0 - cover) * (1.0 - contour)) * uPanelVisibility"
            val premultiply = if (core) "" else " * cover / (1.0 - (1.0 - cover) * (1.0 - contour))"
            return """#version 300 es
precision highp float;
$CLEAR_CONTRAST_GLSL
out vec4 fragColor;
uniform sampler2D uBlur;
uniform vec2 uScreen, uShape, uRasterScale, uRasterOrigin;
uniform vec4 uCrop, uRect;
uniform float uPanelVisibility, uDriftScale;
void main() {
    vec2 frag = $origin;
    vec2 px = vec2(frag.x / uRasterScale.x, uScreen.y - frag.y / uRasterScale.y);
    vec2 centre = 0.5 * (uRect.xy + uRect.zw);
    vec2 halfSize = 0.5 * (uRect.zw - uRect.xy);
    vec2 local = px - centre;
    vec2 nd = local / halfSize;
    $coverage
    vec3 color = texture(uBlur, (px - uCrop.xy) / uCrop.zw).rgb;
    color *= clearContrastGain(color);
    color = mix(color, vec3(0.13, 0.15, 0.18), 0.28);
    color = mix(color, vec3(0.96, 0.98, 1.0), 0.012);
    fragColor = vec4(color$premultiply, $alpha);
}
"""
        }

        private fun widgetFragment(): String {
            var source = GLASS_FRAGMENT_SRC
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end,
                "vec3 evaluateSurface(vec2 p) { return inputWidgetSurface(p, 0.5 * (uRect.xy + uRect.zw)); }\n")
            val partial = source.indexOf("    if (uTransfer.x < 0.16 && uInputs.x < 0.999)")
            val afterPartial = source.indexOf("    return surface;", partial)
            source = source.removeRange(partial, afterPartial)
            val oldOptics = source.indexOf("    } else if (uShape.y > 0.5 && uInputs.x > 0.0) {")
            val afterOptics = source.indexOf("    vec2 local = px - centre;", oldOptics)
            source = source.replaceRange(oldOptics, afterOptics, "    }\n")
            val clock = source.indexOf("    float clock =")
            val clockEnd = source.indexOf(';', clock)
            source = source.replaceRange(clock, clockEnd + 1, "    float clock = 0.0;")
            return source
        }

        private fun clockWidgetFragment(): String {
            var source = standardFragment().replace("uniform vec4 uInputShape;",
                "uniform vec4 uInputShape;\nuniform vec4 uClockCore;\nuniform float uClockProgress;\nuniform vec2 uClockSink;\nuniform float uClockPoolBox;\nuniform float uPlayerJoin;\nuniform vec4 uPlayerOptics;")
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end, CLOCK_WIDGET_SURFACE)
            val optics = source.indexOf("    if (uShape.y > 0.5 && uInputs.x > 0.0) {")
            val opticsEnd = source.indexOf("    vec2 local = px - centre;", optics)
            source = source.replaceRange(optics, opticsEnd,
                "    halfSize = max(uClockCore.xy, vec2(1.0));\n    centre = mix(centre, uClockSink, smoothstep(0.20, 0.43, uClockProgress));\n    centre = mix(centre, uPlayerOptics.xy, uPlayerJoin);\n    halfSize = mix(halfSize, uPlayerOptics.zw, uPlayerJoin);\n")
            val clock = source.indexOf("    float clock =")
            val clockEnd = source.indexOf(';', clock)
            return source.replaceRange(clock, clockEnd + 1,
                "    float clock = 1.0 - smoothstep(0.56, 1.0, uClockProgress);")
        }

        private const val CLOCK_WIDGET_SURFACE = """
vec3 evaluateSurface(vec2 p) {
    vec2 centre = 0.5 * (uRect.xy + uRect.zw);
    vec2 halfSize = max(uClockCore.xy, vec2(1.0));
    vec2 q = (p - uClockSink) / halfSize;
    float len = length(q);
    float metric = min(halfSize.x, halfSize.y);
    vec3 ellipse = vec3((len - 1.0) * metric, q / max(len, 0.001) / halfSize * metric);
    float poolCorner = min(uClockCore.z, metric);
    if (uClockPoolBox > 0.5 && p.y < uClockSink.y) poolCorner *= 1.0 - uPlayerJoin;
    vec3 box = roundedSurface(p - uClockSink, halfSize, poolCorner);
    // The player pours the ink straight into a card-shaped body (uClockPoolBox 1)
    // instead of the clock's usual round orb first.
    vec3 pool = mix(ellipse, box, max(smoothstep(0.56, 1.0, uClockProgress), uClockPoolBox));
    // Let the source streams feed one round reservoir, then hold that orb before bloom.
    // After gathering, evaluate only the reservoir: three coincident drops must not add
    // ridges or widen the sphere as the card begins to expand.
    if (uClockProgress >= 0.43) return pool;
    vec3 a = inputSection(p, centre, uClockAnchors[0], vec2(0.0, uClockGroups.y), 0);
    vec3 b = inputSection(p, centre, uClockAnchors[1], uClockGroups.yz, 1);
    vec3 c = inputSection(p, centre, uClockAnchors[2], vec2(uClockGroups.z, 1.0), 2);
    vec3 fronts = liquidUnion(liquidUnion(a, b, uInputShape.y), c, uInputShape.y);
    pool.x += (1.0 - smoothstep(0.24, 0.43, uClockProgress)) * metric * 1.05;
    return liquidUnion(fronts, pool, uClockCore.w);
}
"""

        private const val VERTEX_SRC = """#version 300 es
in vec2 aPosition;
void main() { gl_Position = vec4(aPosition, 0.0, 1.0); }
"""
        private const val ASSET_FRAGMENT_SRC = """#version 300 es
precision highp float;
out vec4 fragColor;
uniform sampler2D uAsset;
uniform vec2 uScreen;
uniform vec4 uAssetRect;
uniform float uAlpha;
void main() {
    vec2 px = vec2(gl_FragCoord.x, uScreen.y - gl_FragCoord.y);
    vec4 color = texture(uAsset, (px - uAssetRect.xy) / uAssetRect.zw);
    // Android bitmap uploads contain premultiplied colour; the shared blend expects straight alpha.
    fragColor = vec4(color.rgb / max(color.a, 0.0001), color.a * uAlpha);
}
"""
        private const val SWIPE_COMPOSITE_FRAGMENT_SRC = """#version 300 es
precision highp float;
out vec4 fragColor;
uniform sampler2D uSharp, uGlass;
uniform vec2 uScreen;
uniform vec4 uCrop;
uniform vec2 uGlassScale;
// Keep the wallpaper and glass at their natural exposure across the screen.
float screenShade(float y) { return 1.0; }
void main() {
    // The glass layer is premultiplied and bottom-up, filling the target's lower-left corner.
    vec4 glass = texture(uGlass, gl_FragCoord.xy / uScreen * uGlassScale);
    // Under the sheet's opaque body the wallpaper is hidden: skip its read entirely.
    if (glass.a >= 0.999) { fragColor = vec4(glass.rgb, 1.0); return; }
    vec2 px = vec2(gl_FragCoord.x, uScreen.y - gl_FragCoord.y);
    vec3 wall = textureLod(uSharp, (px - uCrop.xy) / uCrop.zw, 0.0).rgb * screenShade(px.y / uScreen.y);
    fragColor = vec4(glass.rgb + wall * (1.0 - glass.a), 1.0);
}
"""
        private const val WALLPAPER_FRAGMENT_SRC = """#version 300 es
precision highp float;
out vec4 fragColor;
uniform sampler2D uSharp;
uniform vec2 uScreen;
uniform vec4 uCrop;
uniform vec2 uRasterScale;
// Keep the wallpaper and glass at their natural exposure across the screen.
float screenShade(float y) { return 1.0; }
void main() {
    vec2 px = vec2(gl_FragCoord.x, uScreen.y - gl_FragCoord.y);
    px = vec2(gl_FragCoord.x / uRasterScale.x, uScreen.y - gl_FragCoord.y / uRasterScale.y);
    fragColor = vec4(textureLod(uSharp, (px - uCrop.xy) / uCrop.zw, 0.0).rgb * screenShade(px.y / uScreen.y), 1.0);
}
"""
        private const val GLASS_FRAGMENT_SRC = """#version 300 es
precision highp float;
$CLEAR_CONTRAST_GLSL
out vec4 fragColor;
uniform sampler2D uSharp, uBlur, uMask, uNormals;
uniform sampler2D uOptics;
uniform float uFineLod;
uniform float uSurfaceOptics, uShoulderLimit;
uniform float uDockFinish;
// Ambient reflection and its horizontal/vertical gradients, reduced on the CPU.
uniform vec3 uEnvironment[3];
uniform vec4 uEnvironmentAccent;
uniform vec4 uWave;
uniform float uWaveHighs;
uniform float uWaveMotion;
uniform vec4 uWaveRect;
uniform sampler2D uWaveTex;
uniform float uWaveTexOn;
uniform vec4 uWaveUv;
uniform float uWaveReveal;
uniform vec3 uWavePulse;
uniform float uPlayerMaterial;
uniform vec3 uWaveColor, uWaveSecondary, uWaveTertiary;
uniform vec4 uWaveAnchors[4];
uniform vec2 uScreen;
uniform vec2 uRasterScale;
uniform vec2 uRasterOrigin;
uniform vec4 uCrop, uRect, uTrail, uMaskRect;
uniform vec2 uShape;
uniform float uClockStrokeRadius;
uniform float uClockMaterial;
uniform float uRefractionDepth;
uniform vec4 uInputs, uClockGroups;
uniform vec2 uClockAnchors[3];
uniform vec4 uInputShape;
uniform vec4 uTransfer, uMergeDrops[3], uMergeModes[3];
uniform vec4 uInputReceivers[3], uInputStreams[3];
uniform vec4 uInputModes[3], uInputBounds[3];
uniform float uFlow, uMaskAmount, uMaskRange;
uniform float uDriftScale;
uniform float uPanelVisibility;

// Keep the wallpaper and glass at their natural exposure across the screen.
float screenShade(float y) { return 1.0; }
vec2 texUv(vec2 p) { return (p - uCrop.xy) / uCrop.zw; }
// The ribbons are part of the scene UNDER the lens. Sample at the same refracted
// coordinates as the wallpaper, before frost, rim illumination and glass shading.
// Music ribbon material helpers.
// Independent smooth deformation and a moving album-color field, inspired by
// the research in docs/SIRI-MUSIC-HYBRID.md. No screen-border geometry is used.
float musicHash(vec2 cell) {
    highp uvec2 bits = uvec2(ivec2(cell));
    highp uint h = bits.x * 1597334677u ^ bits.y * 3812015801u;
    h = (h ^ (h >> 16u)) * 2246822519u;
    h ^= h >> 13u;
    return float(h) * (1.0 / 4294967295.0);
}
float musicNoise(vec2 point) {
    vec2 cell = floor(point);
    vec2 f = fract(point);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float bottom = mix(musicHash(cell), musicHash(cell + vec2(1.0, 0.0)), u.x);
    float top = mix(musicHash(cell + vec2(0.0, 1.0)), musicHash(cell + vec2(1.0, 1.0)), u.x);
    return mix(bottom, top, u.y) * 2.0 - 1.0;
}
vec3 musicColorAt(vec2 point, vec3 primary, vec3 secondary) {
    vec3 color = vec3(0.0);
    float total = 0.0;
    for (int anchor = 0; anchor < 4; ++anchor) {
        vec4 pool = uWaveAnchors[anchor];
        vec2 delta = (point - pool.xy) / max(pool.w, 0.1);
        float weight = exp(-dot(delta, delta) * 2.3) + 0.001;
        color += mix(primary, secondary, pool.z) * weight;
        total += weight;
    }
    return color / total;
}
vec4 siriWaveAt(vec2 scene) {
    vec2 halfSize = max((uWaveRect.zw - uWaveRect.xy) * 0.5, vec2(1.0));
    vec2 q = (scene - (uWaveRect.xy + uWaveRect.zw) * 0.5) / halfSize;
    float compact = 1.0 - uPlayerMaterial;
    float t = uWave.y;
    // Low-frequency smooth noise changes the folds without frame-to-frame jitter.
    float drift = musicNoise(q * 1.45 + vec2(t * 0.12, -t * 0.085)) * uWaveMotion;
    float detail = musicNoise(q * 2.35 + vec2(-t * 0.075, t * 0.105) + vec2(17.2, 9.6)) * uWaveMotion;
    vec2 warped = q + vec2(detail, drift) * mix(0.11, 0.075, compact);
    float x = clamp(q.x * 0.5 + 0.5, 0.0, 1.0);
    float envelope = pow(max(sin(x * 3.14159265), 0.0), 0.75);
    vec3 primary = max(uWaveColor, vec3(0.008));
    vec3 secondary = max(uWaveSecondary, vec3(0.008));
    primary = max(primary - min(min(primary.r, primary.g), primary.b) * 0.20, 0.0);
    secondary = max(secondary - min(min(secondary.r, secondary.g), secondary.b) * 0.20, 0.0);
    primary *= 0.92 / max(max(primary.r, primary.g), max(primary.b, 0.01));
    secondary *= 0.92 / max(max(secondary.r, secondary.g), max(secondary.b, 0.01));
    vec3 tertiary = max(uWaveTertiary, vec3(0.008));
    tertiary = max(tertiary - min(min(tertiary.r, tertiary.g), tertiary.b) * 0.20, 0.0);
    tertiary *= 0.92 / max(max(tertiary.r, tertiary.g), max(tertiary.b, 0.01));
    // Each ribbon keeps its own cover hue; a little shared color flow catches overlaps.
    vec3 flowingColor = musicColorAt(q * 0.5 + 0.5 + vec2(drift, detail) * 0.045, primary, secondary);
    vec3 light = vec3(0.0);
    float density = 0.0;
    for (int layer = 0; layer < 3; ++layer) {
        float i = float(layer);
        float phase = i * 2.094395;
        // Primary: bass. Secondary: vocal range. Tertiary: highs/percussion.
        float band = layer == 0 ? uWave.w : (layer == 1 ? uWave.x : uWaveHighs);
        float pulse = layer == 0 ? uWavePulse.y : (layer == 1 ? uWavePulse.x : uWavePulse.z);
        float course = envelope * (sin(x * 6.0 - t * 0.66 + phase) * (0.32 + band * 0.63)
            + sin(x * 9.0 + t * 0.34 - phase) * 0.13 + detail * 0.12) * uWaveMotion;
        // Broad, independently phased sheets meet at tapered ends. The expanded
        // form keeps a horizontal flow instead of circling the glass perimeter.
        float thump = smoothstep(0.10, 0.85, pulse);
        float expandedCourse = envelope * (
            sin(x * 5.6 - t * 0.62 + phase) * (0.20 + band * 0.47 + thump * 0.38)
            + sin(x * 8.4 + t * 0.31 - phase * 0.8) * (0.08 + band * 0.035)
            + detail * 0.09) * uWaveMotion;
        float d = mix(q.y + drift * 0.045 * envelope - expandedCourse,
            warped.y - course, compact);
        float sweep = x * 5.0;
        float width = (0.12 + (0.5 + 0.5 * sin(sweep - t * 0.37 + phase)) * 0.16
            + band * 0.04) * mix(1.0, max(envelope, 0.15), compact);
        width *= mix(1.45 * max(envelope, 0.15), 1.0, compact);
        // Three independent light widths: bright lip, translucent sheet, broad bloom.
        float edgeWidth = max(1.25 / min(halfSize.x, halfSize.y), 0.009);
        float edgeD = d / edgeWidth;
        float core = exp(-edgeD * edgeD * 0.75);
        float body = smoothstep(-width, -width * 0.18, d)
            * (1.0 - smoothstep(-width * 0.18, edgeWidth * 2.0, d));
        // A luminous surface stretches between its crest and a quiet shared waist.
        // Filling that span gives the expanded form translucent folds, not wires.
        float waist = envelope * sin(x * 3.4 - t * 0.24 + phase * 0.35) * 0.055 * uWaveMotion;
        float sheetY = q.y + drift * 0.045 * envelope;
        float lower = min(waist, expandedCourse);
        float upper = max(waist, expandedCourse);
        float softness = 0.025 + envelope * 0.025;
        float sheet = smoothstep(lower - softness, lower + softness, sheetY)
            * (1.0 - smoothstep(upper - softness, upper + softness, sheetY));
        float crease = 1.0 - clamp(abs(sheetY - expandedCourse) / max(upper - lower, 0.05), 0.0, 1.0);
        body = mix(sheet * (0.50 + crease * 0.50) * 1.9, body, compact);
        float bloomD = d / (0.10 + band * 0.04);
        float bloom = exp(-bloomD * bloomD * 0.7);
        float haloD = d / (0.23 + band * 0.035);
        float halo = exp(-haloD * haloD) * 0.075;
        vec3 ribbonColor = layer == 0 ? primary : (layer == 1 ? secondary : tertiary);
        vec3 tint = mix(ribbonColor, flowingColor, 0.10);
        vec3 rimTint = mix(tint, vec3(1.0), mix(0.10 + pulse * 0.10, 0.025 + pulse * 0.035, compact));
        float highlight = 0.66 + 0.34 * sin(sweep * 2.0 - t * 0.43 + phase + drift * 0.5);
        // Bright overlaps emerge from the layered sheets. Bloom falls off around
        // the floating wave without a flat-face or rounded-rectangle clipping mask.
        light += tint * (body * 0.22 + bloom * 0.20 + halo)
            + rimTint * core * mix(0.85 + pulse * 0.30, 0.50 + pulse * 0.22, compact) * highlight;
        // Local absorption lets the cover hue survive the bright canyon wallpaper.
        density += body * 0.31 + bloom * 0.21 + halo * 0.75;
    }
    float peak = max(max(light.r, light.g), light.b);
    light *= 1.0 / (1.0 + peak * 0.55);
    float endFade = smoothstep(0.0, 0.06, x) * (1.0 - smoothstep(0.94, 1.0, x));
    float fade = endFade * mix(envelope, 1.0, compact);
    return vec4(light * fade * uWave.z, min(density, 0.78) * fade * uWave.z);
}
vec4 tinyWaveAt(vec2 scene, vec2 edgeShift) {
    return siriWaveAt(scene - edgeShift * 0.10);
}
// Distance and analytic derivative travel together. One evaluation replaces the
// five full shape evaluations previously needed for finite-difference normals.
// Music lenses use circular arcs, including a true circle when both radii match.
// Unequal bounds still allow the existing liquid stretch and expanded play capsule.
vec3 circularCornerSurface(vec2 p, vec2 halfSize, float radius) {
    vec2 q = abs(p) - halfSize + radius;
    vec2 outside = max(q, vec2(0.0));
    float lengthOutside = length(outside);
    float distance = min(max(q.x, q.y), 0.0) + lengthOutside - radius;
    vec2 gradient = lengthOutside > 0.0001 ? outside / lengthOutside
        : (q.x > q.y ? vec2(1.0, 0.0) : vec2(0.0, 1.0));
    return vec3(distance, gradient * sign(p + vec2(0.0001)));
}
vec3 roundedSurface(vec2 p, vec2 halfSize, float radius) {
    vec2 q = abs(p) - halfSize + radius;
    vec2 outside = max(q, vec2(0.0));
    float lengthOutside = length(outside);
    float distance = min(max(q.x, q.y), 0.0) + lengthOutside - radius;
    vec2 gradient = lengthOutside > 0.0001 ? outside / lengthOutside
        : (q.x > q.y ? vec2(1.0, 0.0) : vec2(0.0, 1.0));
    // The measured reference has a softer corner than a circular arc (p ~= 2.34).
    // Keep the inexpensive straight-edge path; only curved corners need powers.
    if (outside.x > 0.0 && outside.y > 0.0 && uDockFinish < 0.5) {
        vec2 unit = outside / max(radius, 1.0);
        vec2 powers = pow(unit, vec2(2.35));
        float norm = pow(powers.x + powers.y, 1.0 / 2.35);
        vec2 derivative = pow(unit / max(norm, 0.0001), vec2(1.35));
        float derivativeLength = max(length(derivative), 0.0001);
        distance = (norm * radius - radius) / derivativeLength;
        gradient = derivative / derivativeLength;
    }
    return vec3(distance, gradient * sign(p + vec2(0.0001)));
}
vec3 circleSurface(vec2 p, float radius) {
    float distance = length(p);
    return vec3(distance - radius, p / max(distance, 0.0001));
}
vec3 joinSurfaces(vec3 a, vec3 b, float radius) {
    float h = clamp(0.5 + 0.5 * (b.x - a.x) / max(radius, 0.001), 0.0, 1.0);
    return vec3(mix(b.x, a.x, h) - radius * h * (1.0 - h), mix(b.yz, a.yz, h));
}
// Cubic smooth-min has continuous curvature at the neck, avoiding the visible
// crease of a quadratic blend. Its derivative weights drive the same clear lens.
vec3 liquidUnion(vec3 a, vec3 b, float radius) {
    float h = max(radius - abs(a.x - b.x), 0.0) / max(radius, 0.001);
    float distance = min(a.x, b.x) - h * h * h * radius / 6.0;
    float weightA = a.x < b.x ? 1.0 - 0.5 * h * h : 0.5 * h * h;
    return vec3(distance, mix(b.yz, a.yz, weightA));
}
// A rounded liquid drop with low-frequency surface tension modes. Each section
// gets a different lean and balance of stretching and pear-shaped displacement.
// The analytic normal keeps refraction attached to the moving contour.
vec3 formingInputDrop(vec2 point, float radius, vec4 mode) {
    float c = mode.x, s = mode.y;
    vec2 q = vec2(c * point.x + s * point.y, -s * point.x + c * point.y);
    float len = length(q);
    vec2 n = q / max(len, 0.001);
    float cos2 = n.x * n.x - n.y * n.y;
    float sin2 = 2.0 * n.x * n.y;
    float sin3 = n.y * (3.0 * n.x * n.x - n.y * n.y);
    float cos3 = n.x * (n.x * n.x - 3.0 * n.y * n.y);
    float contour = radius * (1.0 + mode.z * cos2 + mode.w * sin3);
    float derivative = radius * (-2.0 * mode.z * sin2 + 3.0 * mode.w * cos3);
    vec2 gradient = n - derivative / max(len, radius * 0.25) * vec2(-n.y, n.x);
    gradient = vec2(c * gradient.x - s * gradient.y, s * gradient.x + c * gradient.y);
    return vec3(len - contour, gradient);
}
// Sample only one text section. Clamping in the empty side bearings prevents an
// hour from picking up the colon or minute ink as it stretches into its own drop.
vec3 inputSection(vec2 p, vec2 centre, vec2 anchorUv, vec2 clipEdges, int section) {
    vec4 bounds = uInputBounds[section];
    // Beyond this conservative envelope the section cannot affect even a merging
    // neighbour. Skip its texture reads and surface evaluations altogether.
    if (p.x < bounds.x || p.y < bounds.y || p.x > bounds.z || p.y > bounds.w)
        return vec3(10000.0, 0.0, 0.0);
    vec4 receiver = uInputReceivers[section];
    vec3 bead = formingInputDrop(p - receiver.xy, receiver.z, uInputModes[section]);
    if (uInputStreams[section].z < 0.5) return bead;
    vec2 maskSize = max(uMaskRect.zw, vec2(1.0));
    // Invert the radial flow to sample the ORIGINAL ink. Glass closer to the
    // receiver travels into it first, pulling the trailing strokes into a stream.
    vec2 flowPoint = p - receiver.xy;
    float rr = dot(flowPoint, flowPoint);
    float currentRadius = sqrt(max(rr, 1.0));
    float originalRadius = sqrt(rr + uInputStreams[section].x);
    float ratio = max(1.0, originalRadius / currentRadius);
    vec2 radial = flowPoint / currentRadius;
    vec2 sourcePoint = receiver.xy - centre + flowPoint * ratio;
    vec2 low = vec2((clipEdges.x - 0.5) * maskSize.x, -maskSize.y * 0.5);
    vec2 high = vec2((clipEdges.y - 0.5) * maskSize.x, maskSize.y * 0.5);
    vec2 clampedPoint = clamp(sourcePoint, low, high);
    vec2 outside = sourcePoint - clampedPoint;
    float outsideLength = length(outside);
    float distance = uMaskRange;
    vec2 gradient = vec2(0.0);
    // Far-away sections cannot contribute a visible edge. Avoid their texture reads.
    if (outsideLength < uMaskRange) {
        vec2 uv = clampedPoint / maskSize + 0.5;
        vec2 packed = textureLod(uMask, uv, receiver.w).rg;
        distance = (dot(packed, vec2(65280.0, 255.0)) / 65535.0 - 0.5) * 2.0 * uMaskRange;
        gradient = textureLod(uNormals, uv, receiver.w).rg * 2.0 - 1.0;
        gradient *= step(abs(sourcePoint - clampedPoint), vec2(0.0001));
    }
    gradient += outside / max(outsideLength, 0.0001);
    // The inverse map stretches radially and contracts tangentially. Carry
    // that exact Jacobian into the glass normal so refraction follows the flow.
    gradient = ratio * gradient + (1.0 / ratio - ratio) * radial * dot(radial, gradient);
    gradient /= ratio;
    distance = (distance + outsideLength) / ratio - uInputStreams[section].w;
    vec3 ink = vec3(distance, gradient);
    return liquidUnion(ink, bead, uInputStreams[section].y);

}
vec3 inputSections(vec2 p, vec2 centre) {
    float t = uInputs.x;
    if (t >= 1.0) {
        float nearest = clamp(floor((p.x - centre.x) / uInputs.y + 0.5), -1.0, 1.0);
        return circleSurface(p - centre - vec2(nearest * uInputs.y, uInputs.w), uInputs.z);
    }
    // Every source point is now inside its receiver; only the settling drop remains.
    if (uInputShape.w < 0.5) {
        int nearest = int(clamp(floor((p.x - centre.x) / uInputs.y + 0.5), -1.0, 1.0)) + 1;
        vec4 receiver = uInputReceivers[nearest];
        return formingInputDrop(p - receiver.xy, receiver.z, uInputModes[nearest]);
    }
    vec3 hours = inputSection(p, centre, uClockAnchors[0], vec2(0.0, uClockGroups.y), 0);
    vec3 colon = inputSection(p, centre, uClockAnchors[1], uClockGroups.yz, 1);
    vec3 minutes = inputSection(p, centre, uClockAnchors[2], vec2(uClockGroups.z, 1.0), 2);
    float joining = uInputShape.y;
    return liquidUnion(liquidUnion(hours, colon, joining), minutes, joining);
}
vec3 inputWidgetSurface(vec2 p, vec2 centre) {
    vec3 a = formingInputDrop(p - uMergeDrops[0].xy, uMergeDrops[0].z, uMergeModes[0]);
    vec3 b = formingInputDrop(p - uMergeDrops[1].xy, uMergeDrops[1].z, uMergeModes[1]);
    vec3 c = formingInputDrop(p - uMergeDrops[2].xy, uMergeDrops[2].z, uMergeModes[2]);
    vec3 drops = liquidUnion(liquidUnion(a, b, uTransfer.w), c, uTransfer.w);
    vec2 halfSize = mix(vec2(uInputs.z * 1.7320508), (uRect.zw - uRect.xy) * 0.5, uTransfer.z);
    float radius = mix(uInputs.z * 1.7320508, uShape.x, uTransfer.z);
    vec3 pool = roundedSurface(p - centre, halfSize, min(radius, min(halfSize.x, halfSize.y)));
    pool.x += (1.0 - smoothstep(0.28, 0.52, uTransfer.x)) * uMaskRange * 8.0;
    vec3 surface = liquidUnion(drops, pool, uTransfer.w);
    if (uTransfer.x < 0.16 && uInputs.x < 0.999)
        surface = mix(inputSections(p, centre), surface, smoothstep(0.0, 0.16, uTransfer.x));
    return surface;
}
vec3 evaluateSurface(vec2 p) {
    vec2 centre = 0.5 * (uRect.xy + uRect.zw);
    vec2 halfSize = 0.5 * (uRect.zw - uRect.xy);
    if (uShape.y > 0.5 && uTransfer.x >= 0.0) return inputWidgetSurface(p, centre);
    if (uShape.y > 0.5 && uInputs.x >= 0.22) return inputSections(p, centre);
    float progress = 1.0 - uMaskAmount;
    float motion = sin(progress * 3.14159265);
    float radius = clamp(uShape.x, 1.0, min(halfSize.x, halfSize.y));
    vec3 surface = roundedSurface(p - centre, halfSize, radius);
    if (uShape.y > 0.5 && uShape.y < 1.5 && progress < 0.999) {
        float gather = smoothstep(0.0, 0.48, progress);
        vec2 squeeze = mix(vec2(1.0), vec2(0.64, 0.82), gather);
        float squeezeScale = min(squeeze.x, squeeze.y);
        vec2 maskSize = max(uMaskRect.zw, vec2(1.0));
        vec2 maskPoint = (p - centre) / squeeze;
        vec2 uv = maskPoint / maskSize + 0.5;
        vec2 clampedUv = clamp(uv, 0.0, 1.0);
        vec2 outside = maskPoint - clamp(maskPoint, -maskSize * 0.5, maskSize * 0.5);
        float outsideLength = length(outside);
        vec2 packed = textureLod(uMask, clampedUv, 0.0).rg;
        float field = dot(packed, vec2(65280.0, 255.0)) / 65535.0;
        float glyphDistance = (field - 0.5) * 2.0 * uMaskRange;
        vec2 glyphGradient = textureLod(uNormals, clampedUv, 0.0).rg * 2.0 - 1.0;
        glyphGradient *= step(abs(maskPoint), maskSize * 0.5);
        glyphGradient += outside / max(outsideLength, 0.0001);
        glyphGradient *= squeezeScale / squeeze;
        glyphDistance = (glyphDistance + outsideLength) * squeezeScale;
        glyphDistance -= motion * 42.0 * uDriftScale;
        vec3 glyph = vec3(glyphDistance, glyphGradient);
        float growth = smoothstep(0.28, 0.96, progress);
        vec2 poolHalf = mix(vec2(2.0 * uDriftScale), halfSize, growth);
        float poolRadius = mix(min(poolHalf.x, poolHalf.y), radius, smoothstep(0.58, 0.98, progress));
        poolRadius = clamp(poolRadius, 1.0, min(poolHalf.x, poolHalf.y));
        vec3 pool = roundedSurface(p - centre, poolHalf, poolRadius);
        pool.x += (1.0 - smoothstep(0.12, 0.38, progress)) * uMaskRange * 2.0;
        float attraction = smoothstep(0.14, 0.52, progress);
        float join = max(0.01, motion * mix(12.0, 48.0, attraction) * uDriftScale);
        surface = joinSurfaces(glyph, pool, join);
    }
    float flow = uFlow * smoothstep(0.65, 0.98, progress);
    if (flow > 0.5 && uShape.y > 0.5 && uShape.y < 1.5) {
        vec2 h = 0.5 * (uTrail.zw - uTrail.xy);
        float r = clamp(uShape.x, 1.0, min(h.x, h.y));
        vec3 trail = roundedSurface(p - 0.5 * (uTrail.xy + uTrail.zw), h, r);
        surface = joinSurfaces(surface,
            mix(surface, trail, smoothstep(0.65, 1.0, progress)), flow);
    }
    if (uShape.y > 0.5 && uInputs.x > 0.0) {
        surface = mix(surface, inputSections(p, centre), smoothstep(0.0, 0.22, uInputs.x));
    }
    return surface;
}
void main() {
    vec2 frag = gl_FragCoord.xy + uRasterOrigin;
    vec2 px = vec2(frag.x / uRasterScale.x, uScreen.y - frag.y / uRasterScale.y);
    vec3 surface = evaluateSurface(px);
    float dist = surface.x;
    // Culling envelopes return a large positive distance. Their derivative jumps
    // must never widen coverage enough to expose a rectangular drawing boundary.
    float antialias = clamp(fwidth(dist) * 0.75, 0.85, max(0.85, 2.0 * uDriftScale));
    float cover = 1.0 - smoothstep(-antialias, antialias + 0.5 * uDriftScale, dist);
    // Liquid Glass separates itself from a bright scene with a hairline of shade just
    // outside its silhouette (measured ~24% darker on iOS 26), rather than with frost.
    // It starts where the antialiased edge ends, so the two never cancel out.
    // A soft, light shade rather than a drawn line: a thin dark core where the edge
    // fades out, then an exponential tail that blurs away over a few pixels.
    // Only the antialiased edge and the band outside it can show the shade; fully
    // covered glass hides it, so it skips the math and its blur read entirely.
    float contour = 0.0;
    if (dist > -antialias) {
        float edgeEnd = antialias + 0.5 * uDriftScale;
        float outside = max(dist - edgeEnd + 0.9 * uDriftScale, 0.0) / uDriftScale;
        contour = (0.75 * exp(-outside / 0.35) + 0.25 * exp(-outside / 1.6))
            * (1.0 - smoothstep(edgeEnd + 2.0 * uDriftScale, edgeEnd + 3.5 * uDriftScale, dist));
        // Measured deeper over dark rock (~29%) than over bright sky (~22%).
        contour *= mix(0.24, 0.18, dot(textureLod(uBlur, texUv(px), 0.0).rgb, vec3(0.2126, 0.7152, 0.0722)));
    }
    if (cover <= 0.0) {
        if (contour <= 0.0) discard;
        fragColor = vec4(0.0, 0.0, 0.0, contour * uPanelVisibility);
        return;
    }
    // Cached glyph derivatives and analytic union derivatives keep the lens smooth
    // without four additional texture reads and repeated morph calculations.
    vec2 gradient = surface.yz;
    vec2 normal = gradient * inversesqrt(dot(gradient, gradient) + 0.08163265);
    vec2 centre = 0.5 * (uRect.xy + uRect.zw);
    vec2 halfSize = 0.5 * (uRect.zw - uRect.xy);
    if (uShape.y > 0.5 && uTransfer.x >= 0.0) {
        float nearest = clamp(floor((px.x - centre.x) / uInputs.y + 0.5), -1.0, 1.0);
        vec2 beadCentre = centre + vec2(nearest * uInputs.y, uInputs.w);
        centre = mix(beadCentre, centre, uTransfer.y);
        halfSize = mix(vec2(uInputs.z), halfSize, max(uTransfer.y, uTransfer.z));
    } else if (uShape.y > 0.5 && uInputs.x > 0.0) {
        // Each separated bead has its own lens centre, rather than one wide lens.
        float nearest = clamp(floor((px.x - centre.x) / uInputs.y + 0.5), -1.0, 1.0);
        vec2 beadCentre = centre + vec2(nearest * uInputs.y, uInputs.w);
        float split = smoothstep(0.35, 1.0, uInputs.x);
        centre = mix(centre, beadCentre, split);
        halfSize = mix(halfSize, vec2(uInputs.z), split);
    }
    vec2 local = px - centre;
    float card = step(0.5, uShape.y) * (1.0 - step(1.5, uShape.y));
    float progress = 1.0 - uMaskAmount;
    float clock = card * (1.0 - smoothstep(0.55, 1.0, progress)) * (1.0 - uInputs.x) * (uTransfer.x < 0.0 ? 1.0 : 0.0);
    // Both stationary pills borrow the clock material without borrowing its glyph geometry.
    float clockMaterial = max(clock, uClockMaterial);
    float gentleBody = max(card, uClockMaterial);
    float glyphGlass = clock * (1.0 - uClockMaterial);
    // One optical recipe for the clock, navigation pill, dock, and expanded widget.
    // Scale only the bevel to fit each silhouette rather than changing the material.
    float panelBand = min(uShape.x * 1.6, min(halfSize.x, halfSize.y) * mix(0.92, 0.68, card));
    float band = mix(panelBand, 30.0 * uDriftScale, clockMaterial);
    // Use the cross-section of the piece, or the measured numeral stroke.
    // The bend ends 30% of the full thickness inward from each side.
    float opticalRadius = mix(min(halfSize.x, halfSize.y), max(uClockStrokeRadius, 1.0), clock);
    // The large player is cut from the clock's glass: the same rounded bevel as a digit
    // stroke runs around its rim, so the card bends light like the time does.
    opticalRadius = mix(opticalRadius, max(uClockStrokeRadius, 1.0), uPlayerMaterial);
    if (uRefractionDepth > 0.0) opticalRadius = uRefractionDepth;
    // Lock-screen numerals are solid rods: the bend runs from each edge to the
    // centreline with no flat face, as on iOS 26. Panels keep their clear face.
    opticalRadius = clamp(opticalRadius * mix($BEND_HALF_FRACTION, 1.0, glyphGlass), 1.0 * uDriftScale, uShoulderLimit);
    // Rounded boxes must finish before their interior nearest-edge normals switch.
    // Numeral contours instead follow their measured stroke cross-section.
    float cornerLimit = mix(max(uShape.x * 0.90, 1.0 * uDriftScale), uShoulderLimit, glyphGlass);
    opticalRadius = min(opticalRadius, cornerLimit);
    float edgeDepth = clamp(-dist / max(opticalRadius, 1.0), 0.0, 1.0);
    // Let the material body roll into its clear lip along the actual curved contour.
    // A quintic ramp has zero slope and curvature at both ends, avoiding a new
    // visible join where the shoulder meets the uniformly frosted face.
    float finishWidth = opticalRadius;
    float finishT = clamp(-dist / max(finishWidth, 1.0), 0.0, 1.0);
    float surfaceFinish = finishT * finishT * finishT * (finishT * (finishT * 6.0 - 15.0) + 10.0);
    // The bent and flat glass share one icy transmission. Only the last three
    // screen pixels ease into the silhouette; the lens still spans the full shoulder.
    float transmissionFinish = smoothstep(0.0, max(3.0 * uDriftScale, 1.0), -dist);
    float rim = 1.0 - edgeDepth;
    vec4 optical = texture(uOptics, vec2((edgeDepth * 511.0 + 0.5) / 512.0, 0.5));
    float roundedBend = optical.r;
    // Refract the backdrop first, then give the curved ray the same fine diffusion
    // and broad frost as the aligned face so the two don't switch material in motion.
    float flex = sin(progress * 3.14159265) * card;
    float lensPower = -opticalRadius * 2.0 * (1.0 + flex * 0.04) * (1.0 + 0.5 * glyphGlass);
    vec2 nd = local / halfSize;
    float warp = 1.0;
    vec2 refracted = centre + local * warp + normal * lensPower * roundedBend;
    vec2 uv = texUv(refracted);
    float fineLevel = uFineLod;
    vec3 clearGlass = textureLod(uSharp, uv, fineLevel).rgb;
    // Subtle spectral separation only at the bevel.
    // Unconditional on purpose: branching around these reads measured far slower on
    // the Mali-G52 (dock motion: 8 frames over 20 ms without the branch, 75 with it).
    vec2 dispersion = -normal * lensPower * roundedBend * 0.008 / uCrop.zw;
    clearGlass.r = textureLod(uSharp, uv + dispersion, fineLevel).r;
    clearGlass.b = textureLod(uSharp, uv - dispersion, fineLevel).b;
    vec3 blurred = texture(uBlur, uv).rgb;
    // Adapt only the transmitted wallpaper. Music light is composed afterward,
    // so the background cannot turn the ribbons or paused glow up and down.
    float contrastGain = mix(1.0, clearContrastGain(blurred), transmissionFinish);
    clearGlass *= contrastGain;
    blurred *= contrastGain;
    // Keep the neutral lift in the transmitted backdrop, before independent music light.
    float neutralDiffusion = neutralDiffusionLift(clearGlass) * transmissionFinish;
    clearGlass += vec3(neutralDiffusion);
    blurred += vec3(neutralDiffusion);
    // Regular glass is a lit pane: an even additive lift (iOS 26 measures about
    // +0.13 over a bright sky, +0.10 over dark rock), not a frost or white mix.
    float backdropLight = dot(blurred, vec3(0.2126, 0.7152, 0.0722));
    vec3 lift = vec3(0.06 + 0.045 * backdropLight);
    clearGlass += lift;
    blurred += lift;
    if (uWave.z > 0.0) {
        // Flat-face rays stay in scene coordinates. Only the expanded glow that
        // reaches the curved shoulder receives its small optical displacement.
        // Preserve the approved compact pill's sampling depth.
        float waveRefraction = mix(0.32, 0.06 * roundedBend, uPlayerMaterial);
        vec2 wavePoint = mix(px, refracted, waveRefraction);
        vec4 wave;
        // Only one wave is evaluated: both player sizes share the flowing silk material.
        if (uWaveTexOn > 0.5) wave = texture(uWaveTex, (vec2(wavePoint.x, uScreen.y - wavePoint.y) / uScreen) * uWaveUv.xy + uWaveUv.zw);
        else wave = tinyWaveAt(wavePoint, normal * roundedBend * 5.0 * uDriftScale);
        // While the selector glides out, the light exists only behind (left of) it.
        wave *= 1.0 - smoothstep(uWaveReveal - 90.0 * uDriftScale, uWaveReveal, px.x);
        // Use the same exposure for the music light and the surrounding glass.
        float exposure = max(mix(screenShade(px.y / uScreen.y), screenShade(centre.y / uScreen.y), uClockMaterial), 0.2);
        clearGlass = clearGlass * (1.0 - wave.a) + wave.rgb / exposure;
        blurred = blurred * (1.0 - wave.a) + wave.rgb / exposure;
    }
    // Glass surface finish.
    // Clearer panels keep the photograph recognizable; a little more frost belongs
    // to the small free lenses. The clock's light is applied separately below.
    float frost = clamp(mix(mix(0.28, 0.24, card), 0.24, uClockMaterial), 0.0, 1.0);
    // The dock keeps 70% fine-scattered transmission plus 30% broad diffusion.
    // Reuse the existing blur; small lenses and the music/player material stay clear.
    frost = mix(frost, 0.30, uDockFinish);
    // The lock-screen numerals are clear glass: the scene stays sharp through them.
    frost *= 1.0 - 0.85 * glyphGlass;
    frost *= transmissionFinish;
    vec3 color = mix(clearGlass, blurred, frost);
    // Keep edge absorption tight and light instead of shading the whole stroke.
    color *= mix(1.0, mix(0.98, 1.0, clockMaterial), transmissionFinish);
    color = mix(color, vec3(0.96, 0.98, 1.0), 0.012 * transmissionFinish);
    // All reflection terms vanish beyond the optical shoulder. Skip them on the
    // large flat player face instead of evaluating light that multiplies by zero.
    if (rim > 0.0) {
    // The same calibrated cross-section supplies ray displacement and 3D normals.
    // Broad highlights follow the curved shoulder and disappear on its flat face.
    vec3 surfaceNormal = normalize(vec3(normal * optical.b, optical.g));
    vec3 topHalf = vec3(0.0, -0.18, 0.9836666);
    vec3 bottomHalf = vec3(0.0, 0.20, 0.9797959);
    float topSpecular = max(pow(max(dot(surfaceNormal, topHalf), 0.0), 60.0) - pow(topHalf.z, 60.0), 0.0);
    float bottomSpecular = max(pow(max(dot(surfaceNormal, bottomHalf), 0.0), 60.0) - pow(bottomHalf.z, 60.0), 0.0);
    float topFacing = max(-normal.y, 0.0);
    // Fixed studio lights read as inset bands on panels and small glass controls.
    // Only the solid-rod numerals need this cross-section sculpting. Other glass
    // gets its depth from transmission, caustics and the silhouette reflection.
    float sculptedReflection = glyphGlass * uSurfaceOptics;
    color *= 1.0 - 0.096 * topFacing * topFacing * optical.b * optical.b * sculptedReflection;
    vec3 reflectedLight = uEnvironment[0] + normal.x * uEnvironment[1] + normal.y * uEnvironment[2];
    // Concentration where a bright transmitted ray borders a darker colored field.
    // Reuse the two backdrop scales: a uniform field produces no caustic. This
    // supplies the icy colored flare where content crosses a curved side wall.
    float focusing = clamp(dot(max(clearGlass - blurred, vec3(0.0)),
        vec3(0.2126, 0.7152, 0.0722)) * 8.0, 0.0, 1.0);
    float sideWall = normal.x * normal.x;
    float curvature = min(4.0 * optical.g * optical.b, 1.0);
    // The rod numerals curve across their whole width; there the colored flare
    // would tint every refracted feature, so it stays on the panels' shoulders.
    float caustic = focusing * sideWall * curvature * (1.0 - surfaceFinish) * (1.0 - glyphGlass) * uSurfaceOptics;
    color = mix(color, blurred, 0.65 * caustic);
    color += (vec3(0.018) + uEnvironmentAccent.rgb * 0.14) * caustic;
    color = mix(color, mix(reflectedLight, vec3(1.0), 0.75),
        (0.25 * topSpecular + 0.08 * bottomSpecular) * sculptedReflection);
    // A single silhouette reflection finishes the surface. Separate inset light
    // and dark contours would make this continuous lens look like stacked glass.
    if (-dist < opticalRadius * 0.25 + 6.0 * uDriftScale) {
    // The polished lip reflects a larger neighborhood than the transmitted ray.
    // Nearby saturated colors can therefore appear around a clear grey control.
    float lipDistance = (dist / max(uDriftScale, 0.5) + 0.70) / 1.40;
    float lip = exp(-lipDistance * lipDistance * 2.0);
    // Liquid Glass lights sit up-left of the screen. The silhouette answers with two
    // diagonal lobes (measured ~30/210 degrees on iOS 26) instead of an even outline:
    // white where it faces a light, the nearby hue only faintly between them.
    float facing = dot(normal, vec2(-0.6, -0.8));
    float lobes = pow(max(facing, 0.0), 4.5) + 0.55 * pow(max(-facing, 0.0), 4.5);
    vec3 lipLight = mix(reflectedLight, uEnvironmentAccent.rgb,
        uEnvironmentAccent.a * 0.35 * uSurfaceOptics);
    lipLight = mix(lipLight, vec3(1.0), lobes * uSurfaceOptics);
    float fresnel = 0.12 + 0.88 * optical.a;
    color = mix(color, lipLight, lip * fresnel * mix(1.0, 0.40 + 0.60 * lobes, uSurfaceOptics));
    }
    }
    // Keep both pills evenly exposed instead of adding a sun-like top wash.
    float shade = mix(screenShade(px.y / uScreen.y), screenShade(centre.y / uScreen.y), uClockMaterial);
    // The antialiased silhouette also carries the contour's shade beneath it.
    float alpha = 1.0 - (1.0 - cover) * (1.0 - contour);
    fragColor = vec4(color * shade * cover / alpha, alpha * uPanelVisibility);
}
"""
    }
}
