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
    var recoilRight: Float = 0f
)

/** One immutable UI-to-GL handoff prevents partially updated music geometry. */
data class MusicGlassFrame(
    val connected: Boolean = false, val x: Float = 0f, val y: Float = 0f,
    val rx: Float = 0f, val ry: Float = 0f, val join: Float = 0f, val free: Boolean = false, val phase: Float = 0f
)

data class MusicWaveFrame(val energy: Float = 0f, val time: Float = 0f,
    val color: Int = 0, val amount: Float = 0f, val secondary: Int = 0, val bass: Float = 0f,
    val vocalPulse: Float = 0f, val bassPulse: Float = 0f)

/** Immutable geometry for the clock-to-player handoff, in root pixels. */
data class MusicPlayerFrame(val progress: Float = 0f,
    val left: Float = 0f, val top: Float = 0f, val right: Float = 0f, val bottom: Float = 0f,
    val expandedLeft: Float = 0f, val expandedTop: Float = 0f,
    val expandedRight: Float = 0f, val expandedBottom: Float = 0f, val seed: Float = 0f,
    /** Bottom of the expanded card's control section, where the wave lives; 0 = whole card. */
    val waveBottom: Float = 0f)

/** Full-resolution glass with cached gradients and bounded draw regions. */
class GlassRenderer : GLSurfaceView.Renderer {
    val panels = Array(MAX_PANELS) { GlassPanel() }
    @Volatile var musicPlayer = MusicPlayerFrame()
    private val extraScratch = FloatArray(8)
    private var drawingPlayer = MusicPlayerFrame()
    @Volatile var musicWave = MusicWaveFrame()
    private var drawingWave = MusicWaveFrame()
    @Volatile var musicFlight: MusicFlight? = null
    @Volatile var musicFrame = MusicGlassFrame()
    @Volatile var panelCount = 0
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

    private data class Wallpaper(val sharp: Bitmap, val blurred: Bitmap, val canyonGlass: Boolean)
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
    private var widgetProgram: Program? = null
    private var combinedProgram: Program? = null
    private var clockProgram: Program? = null
    private var musicProgram: Program? = null
    private var musicBeadProgram: Program? = null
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
    private var normalsTexture = 0
    private var surfaceWidth = 1
    private var surfaceHeight = 1
    private var textureWidth = 1
    private var textureHeight = 1
    // Cache stationary wallpaper, dock and settled clock/card at native resolution.
    // The small nav PNG and every moving liquid shape are drawn above that cache.
    private var backdropFramebuffer = 0
    /** Reduced-resolution music wave, rendered once per frame while the player animates or is open. */
    private var waveFramebuffer = 0
    private var waveTexture = 0
    private var waveTexWidth = 0
    private var waveTexHeight = 0
    private var waveProgram: Program? = null
    private var waveTexReady = false
    private var backdropTexture = 0
    private var backdropWidth = 0
    private var backdropHeight = 0
    private var backdropDirty = true
    private var cachedPanelCount = -1
    private var cachedDynamicMask = -1
    private val staticGeometry = FloatArray(MAX_PANELS * 6) { Float.NaN }
    private val framebufferId = IntArray(1)
    private val crop = FloatArray(4)
    private val vertices = FloatArray(8)
    private val textureId = IntArray(1)
    private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    // Uniform/attribute locations belong to a linked program, so resolve them once.
    private class Program(fragment: String) {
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
            }
        }
    }

    fun setPanelAssets(nav: Bitmap, dock: Bitmap) {
        pendingPanelAssets.getAndSet(PanelAssets(nav, dock))?.let { it.nav.recycle(); it.dock.recycle() }
    }

    fun setWallpaper(sharp: Bitmap, blurred: Bitmap, canyonGlass: Boolean = false) {
        pendingWallpaper.set(Wallpaper(sharp, blurred, canyonGlass))
    }

    fun setMask(field: ClockDistanceField.Field) {
        pendingMask.getAndSet(field)?.recycle()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_STENCIL_TEST)
        sharpTexture = 0; blurTexture = 0; maskTexture = 0; normalsTexture = 0
        backdropFramebuffer = 0; backdropTexture = 0
        backdropWidth = 0; backdropHeight = 0
        waveFramebuffer = 0; waveTexture = 0; waveTexWidth = 0; waveTexHeight = 0
        backdropDirty = true
        staticGeometry.fill(Float.NaN)
        wallpaperProgram = Program(WALLPAPER_FRAGMENT_SRC)
        waveProgram = Program(waveFragment())
        glassProgram = Program(standardFragment())
        widgetProgram = Program(widgetFragment())
        combinedProgram = Program(GLASS_FRAGMENT_SRC)
        clockProgram = Program(clockWidgetFragment())
        musicProgram = Program(musicFragment())
        musicBeadProgram = Program(musicBeadFragment())
        assetProgram = Program(ASSET_FRAGMENT_SRC)
        navAssetTexture = 0; dockAssetTexture = 0; loggedAssets = 0
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = max(1, width)
        surfaceHeight = max(1, height)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        backdropDirty = true
        Log.i("GlassSurface", "buffer=${surfaceWidth}x${surfaceHeight} renderer=${GLES20.glGetString(GLES20.GL_RENDERER)}")
    }

    override fun onDrawFrame(gl: GL10?) {
        drawingPlayer = musicPlayer
        drawingWave = musicWave
        uploadPendingTextures()
        val flight = musicFlight
        val motion = flight?.path?.frame(flight.progressAt(System.nanoTime()), returning = flight.to < flight.from) ?: musicFrame
        // The music light fills in behind the departing selector (root px; open = no limit).
        waveReveal = if (motion.phase > 0f && motion.phase < 1f) motion.x - motion.rx * .3f else NO_REVEAL_LIMIT
        panels[0].apply {
            // The pill was pulled toward the bead; when it lets go its edge springs back
            // past rest and wobbles, opposite in phase to the bead's own pop.
            recoilRight = flight?.path?.popAt(motion.phase)?.let { -it * 7f * displayDensity } ?: 0f
            musicHost = motion.connected
            musicX = motion.x; musicY = motion.y
            musicHalfWidth = motion.rx; musicHalfHeight = motion.ry; musicJoin = motion.join
            musicExtra.fill(0f)
        }
        panels[3].apply {
            left = if (motion.free) motion.x - motion.rx else 0f
            right = if (motion.free) motion.x + motion.rx else 0f
            top = if (motion.free) motion.y - motion.ry else 0f
            bottom = if (motion.free) motion.y + motion.ry else 0f
            cornerRadius = min(motion.rx, motion.ry)
        }
        val player = drawingPlayer
        val playerT = player.progress
        panels[1].dynamic = playerT > 0f
        if (player.right > player.left) {
            // One liquid gesture: the clock pools and flows up while the pill drips
            // down toward it, stretching into the large player's height. They meet at
            // the card's final bottom edge, then the card spreads to full width.
            val grow = LiquidMotion.smooth(.10f, PLAYER_HANDOFF, playerT)
            val spread = LiquidMotion.smooth(.42f, .95f, playerT)
            // Every edge grows on its own clock (different each opening), so the card
            // swells unevenly like poured liquid; all edges still land exactly.
            val growBottom = playerEdge(player, 21, .10f, PLAYER_HANDOFF, playerT)
            val spreadLeft = playerEdge(player, 22, .42f, .92f, playerT)
            val spreadRight = playerEdge(player, 23, .42f, .92f, playerT)
            // Taking in the liquid: a quick squash-and-recover ripple that dies away.
            val accept = ((playerT - CLOCK_HANDOFF + .04f) / .26f).coerceIn(0f, 1f)
            val ripple = if (accept > 0f && accept < 1f)
                kotlin.math.sin(accept * Math.PI * 3.0).toFloat() * (1f - accept) * (1f - accept) else 0f
            val seed = player.seed * 6.2831855f
            val d = displayDensity
            // The body drifts and its leading edge sloshes, returning to rest at both ends.
            val drift = kotlin.math.sin(playerT * Math.PI).toFloat() * (player.seed - .5f) * 22f * d
            val slosh = kotlin.math.sin(playerT * 10.5f + seed).toFloat() * 3.5f * d * kotlin.math.sin(grow * Math.PI).toFloat()
            val sourceX = (player.left + player.right) * .5f + drift
            val clockY = (panels[1].top + panels[1].bottom) * .5f
            val orbs = playerOrbs(player, clockY, playerT)
            panels[0].apply {
                val smallHalf = (player.right - player.left) * .5f
                val bigHalf = (player.expandedRight - player.expandedLeft) * .5f
                val squash = ripple * 7f * d
                // Arrival bounce: a quick swell past the final shape, a small dip back,
                // then it snaps to rest exactly at the end.
                val settle = ((playerT - .84f) / .16f).coerceIn(0f, 1f)
                val bounce = if (settle > 0f && settle < 1f)
                    kotlin.math.sin(settle * Math.PI * 1.6).toFloat() * (1f - settle) * (1f - settle) else 0f
                val popX = bounce * 14f * d; val popY = bounce * 8f * d
                left = sourceX - (smallHalf + (bigHalf - smallHalf) * spreadLeft) - squash - popX
                right = sourceX + (smallHalf + (bigHalf - smallHalf) * spreadRight) + squash + popX
                top = player.top + (player.expandedTop - player.top) * grow + squash * .35f - popY
                bottom = player.bottom + (player.expandedBottom - player.bottom) * growBottom + slosh - squash * .6f + popY
                cornerRadius = (17.6f + (32f - 17.6f) * grow) * displayDensity
                if (playerT > .06f && playerT < .48f) {
                    musicHost = true
                    for (i in 0..2) {
                        val o = i * 4
                        val drop = FloatArray(4)
                        if (playerT < CLOCK_HANDOFF) {
                            // The pill reaches a drip toward each incoming stream, each on
                            // its own timing, so it looks eager to take the liquid in.
                            val start = .06f + playerRandom(player.seed, 40 + i) * .08f
                            val reach = LiquidMotion.smooth(start, CLOCK_HANDOFF, playerT)
                            val size = (5f + 9f * reach) * d * (1f + .14f * kotlin.math.sin(playerT * 17f + seed * 1.7f + i * 2.1f).toFloat())
                            // Apple-style spacing: once an orb is within GLASS_SPACING of the
                            // pill, a neck reaches all the way across and thickens as the gap
                            // closes, so the two are joined before they actually touch.
                            val orbTop = orbs[o + 1] - orbs[o + 3]
                            val proximity = (1f - (orbTop - bottom) / (GLASS_SPACING * d)).coerceIn(0f, 1f)
                            val bridge = proximity * proximity * (3f - 2f * proximity)
                            val root = bottom - 6f * d
                            val tip = min(orbTop + 2f * d, bottom + size * 2.2f) +
                                (orbTop + 3f * d - min(orbTop + 2f * d, bottom + size * 2.2f)) * bridge
                            drop[0] = orbs[o]
                            drop[2] = size * .9f + (orbs[o + 2] * .7f - size * .9f).coerceAtLeast(0f) * bridge
                            drop[3] = max(size * 1.2f, (tip - root) * .5f * bridge)
                            drop[1] = tip - drop[3]
                        } else {
                            // Accepting it: each orb now belongs to the pill, swells as the
                            // neck pulls it in, then is drawn into the edge.
                            val begin = CLOCK_HANDOFF + playerRandom(player.seed, 50 + i) * .04f
                            val absorb = LiquidMotion.smooth(begin, begin + .12f, playerT)
                            val gulp = 1f + .35f * kotlin.math.sin(absorb * Math.PI).toFloat()
                            drop[0] = orbs[o]; drop[1] = orbs[o + 1]
                            drop[2] = orbs[o + 2] * gulp; drop[3] = orbs[o + 3] / gulp
                        }
                        if (i == 1) {
                            musicX = drop[0]; musicY = drop[1]; musicHalfWidth = drop[2]; musicHalfHeight = drop[3]
                        } else {
                            val e = if (i == 0) 0 else 4
                            for (k in 0..3) musicExtra[e + k] = drop[k]
                        }
                    }
                    val merge = LiquidMotion.smooth(CLOCK_HANDOFF, .48f, playerT)
                    // Generous blending while shapes are connecting, crisp again at rest.
                    musicJoin = (if (playerT < CLOCK_HANDOFF) 16f else 22f - 12f * merge) * d
                }
            }
        }
        if (playerT > 0f) panels[3].apply { left = 0f; right = 0f; top = 0f; bottom = 0f }
        if (sharpTexture == 0) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            return
        }
        val scale = max(surfaceWidth.toFloat() / textureWidth, surfaceHeight.toFloat() / textureHeight)
        crop[0] = (surfaceWidth - textureWidth * scale) / 2f
        crop[1] = (surfaceHeight - textureHeight * scale) / 2f
        crop[2] = textureWidth * scale
        crop[3] = textureHeight * scale
        val canCache = ensureBackdrop()
        val count = panelCount.coerceIn(0, MAX_PANELS)
        checkStaticGeometry(count)
        // Texture units are global GL state; bind once for the whole frame.
        bindTexture(0, sharpTexture)
        bindTexture(1, blurTexture)
        bindTexture(2, maskTexture)
        bindTexture(3, normalsTexture)
        renderWaveTexture()
        if (canCache) {
            if (backdropDirty) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, backdropFramebuffer)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                drawWallpaper()
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                for (i in 0 until count) if (!isLivePanel(panels[i])) drawPanel(panels[i])
                GLES20.glDisable(GLES20.GL_BLEND)
                backdropDirty = false
            }
            // A 1:1 copy, with no scaling or reduced-resolution intermediate.
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, backdropFramebuffer)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
            GLES30.glBlitFramebuffer(0, 0, surfaceWidth, surfaceHeight,
                0, 0, surfaceWidth, surfaceHeight, GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            for (i in 0 until count) if (isLivePanel(panels[i])) drawPanel(panels[i])
        } else {
            // Retain a full-quality direct path if an off-screen target is unavailable.
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawWallpaper()
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            for (i in 0 until count) drawPanel(panels[i])
        }
        GLES20.glDisable(GLES20.GL_BLEND)
        exportPanelDirectory?.takeIf { panels[0].right > panels[0].left &&
            panels[2].right > panels[2].left && !panels[0].musicHost }?.let { directory ->
            exportPanelDirectory = null
            runCatching { exportPanelPngs(directory) }
                .onSuccess { Log.i("GlassAssets", "Exported canyon nav and dock PNGs") }
                .onFailure { Log.e("GlassAssets", "PNG export failed", it) }
        }
    }

    private fun exportPanelPngs(directory: File) {
        exportingPanels = true
        directory.mkdirs()
        val framebuffer = IntArray(1)
        val texture = IntArray(1)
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

    private fun isLivePanel(p: GlassPanel): Boolean = p.dynamic || p.musicHost || p.flow > 0f ||
        p.inputProgress > 0f || p.widgetTransfer >= 0f || p.clockTransfer >= 0f ||
        (p.maskAmount > .001f && p.maskAmount < .999f)

    private fun checkStaticGeometry(count: Int) {
        var dynamicMask = 0
        for (i in 0 until count) if (isLivePanel(panels[i])) dynamicMask = dynamicMask or (1 shl i)
        if (dynamicMask != cachedDynamicMask) {
            backdropDirty = true
            cachedDynamicMask = dynamicMask
        }
        if (count != cachedPanelCount) {
            backdropDirty = true
            cachedPanelCount = count
        }
        for (i in 0 until count) {
            val p = panels[i]
            if (isLivePanel(p)) continue
            val index = i * 6
            if (staticGeometry[index] != p.left || staticGeometry[index + 1] != p.top ||
                staticGeometry[index + 2] != p.right || staticGeometry[index + 3] != p.bottom ||
                staticGeometry[index + 4] != p.cornerRadius || staticGeometry[index + 5] != p.maskAmount
            ) {
                backdropDirty = true
                staticGeometry[index] = p.left; staticGeometry[index + 1] = p.top
                staticGeometry[index + 2] = p.right; staticGeometry[index + 3] = p.bottom
                staticGeometry[index + 4] = p.cornerRadius; staticGeometry[index + 5] = p.maskAmount
            }
        }
    }

    private fun ensureBackdrop(): Boolean {
        if (backdropFramebuffer != 0 && backdropWidth == surfaceWidth && backdropHeight == surfaceHeight) return true
        if (backdropFramebuffer != 0) {
            framebufferId[0] = backdropFramebuffer
            GLES30.glDeleteFramebuffers(1, framebufferId, 0)
        }
        if (backdropTexture != 0) {
            textureId[0] = backdropTexture
            GLES20.glDeleteTextures(1, textureId, 0)
        }
        GLES20.glGenTextures(1, textureId, 0)
        backdropTexture = textureId[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, backdropTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            surfaceWidth, surfaceHeight, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES30.glGenFramebuffers(1, framebufferId, 0)
        backdropFramebuffer = framebufferId[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, backdropFramebuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, backdropTexture, 0)
        val complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        backdropWidth = surfaceWidth; backdropHeight = surfaceHeight
        backdropDirty = true
        if (!complete) {
            Log.w("GlassSurface", "Native-resolution backdrop cache unavailable; using direct rendering")
            framebufferId[0] = backdropFramebuffer
            GLES30.glDeleteFramebuffers(1, framebufferId, 0)
            textureId[0] = backdropTexture
            GLES20.glDeleteTextures(1, textureId, 0)
            backdropFramebuffer = 0; backdropTexture = 0
        }
        return complete
    }

    private fun drawWallpaper() {
        val program = wallpaperProgram ?: return
        if (program.id == 0) return
        program.use()
        bindQuad(program, -1f, -1f, 1f, 1f)
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES20.glUniform4fv(program.u("uCrop"), 1, crop, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Use the bundled, wallpaper-matched PNG at its native crop. Morphs still shade live. */
    private fun drawPanelAsset(panel: GlassPanel, hostBase: Boolean = false): Boolean {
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
        if (index == 2 && (l != 112f || t != 804f || r != 1808f || b != 1020f)) return false
        program.use()
        bindTexture(4, texture)
        GLES20.glUniform1i(program.u("uAsset"), 4)
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES20.glUniform4f(program.u("uAssetRect"), l, t, r - l, b - t)
        bindQuad(program, l / surfaceWidth * 2f - 1f, 1f - b / surfaceHeight * 2f,
            r / surfaceWidth * 2f - 1f, 1f - t / surfaceHeight * 2f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (loggedAssets and (1 shl index) == 0) {
            Log.i("GlassAssets", "Drawing bundled canyon PNG: " + if (index == 0) "nav" else "dock")
            loggedAssets = loggedAssets or (1 shl index)
        }
        return true
    }

    private val waveRectScratch = FloatArray(4)
    private var waveReveal = NO_REVEAL_LIMIT

    /** The wave's frame in surface pixels; while opening it zooms from the pill to the card. */
    private fun waveRect(panel: GlassPanel, sx: Float, sy: Float) {
        val left = panel.left * sx; val top = panel.top * sy
        val right = panel.right * sx; val bottom = panel.bottom * sy
        if (panel === panels[0] && drawingPlayer.progress > 0f && drawingPlayer.right > drawingPlayer.left) {
            // Opening the player zooms into the music: the wave's frame grows from the
            // pill to the large card (overshooting a little) around the moving glass.
            val p = drawingPlayer
            val zoom = LiquidMotion.smooth(0f, .92f, p.progress)
            val magnify = 1f + .14f * kotlin.math.sin(zoom * Math.PI).toFloat()
            val halfW = ((p.right - p.left) + ((p.expandedRight - p.expandedLeft) - (p.right - p.left)) * zoom) * .5f * sx * magnify
            // The vertical card keeps the wave in its top (controls) section, above the art.
            val waveBottom = if (p.waveBottom > 0f) p.waveBottom else p.expandedBottom
            val halfH = ((p.bottom - p.top) + ((waveBottom - p.expandedTop) - (p.bottom - p.top)) * zoom) * .5f * sy * magnify
            val cx = (left + right) * .5f
            val glassCy = (top + bottom) * .5f
            val cy = glassCy + ((p.expandedTop + waveBottom) * .5f * sy - glassCy) * zoom
            waveRectScratch[0] = cx - halfW; waveRectScratch[1] = cy - halfH
            waveRectScratch[2] = cx + halfW; waveRectScratch[3] = cy + halfH
        } else {
            waveRectScratch[0] = left; waveRectScratch[1] = top
            waveRectScratch[2] = right; waveRectScratch[3] = bottom
        }
    }

    private fun waveAmount(panel: GlassPanel): Float {
        // The zoomed wave is magnified mid-opening; ease it a little so its
        // overlapping strands do not pile up into white.
        val morphDim = 1f - .35f * kotlin.math.sin(drawingPlayer.progress * Math.PI).toFloat()
        return if (panel === panels[0] && !exportingPanels) drawingWave.amount * morphDim else 0f
    }

    private fun setWaveUniforms(program: Program, panel: GlassPanel) {
        GLES20.glUniform1f(program.u("uPlayerMaterial"), if (panel === panels[0]) LiquidMotion.smooth(.76f, 1f, drawingPlayer.progress) else 0f)
        val wave = drawingWave
        GLES20.glUniform4f(program.u("uWave"), wave.energy, wave.time, waveAmount(panel), wave.bass)
        GLES20.glUniform2f(program.u("uWavePulse"), wave.vocalPulse, wave.bassPulse)
        GLES20.glUniform3f(program.u("uWaveColor"), android.graphics.Color.red(wave.color) / 255f,
            android.graphics.Color.green(wave.color) / 255f, android.graphics.Color.blue(wave.color) / 255f)
        GLES20.glUniform3f(program.u("uWaveSecondary"), android.graphics.Color.red(wave.secondary) / 255f,
            android.graphics.Color.green(wave.secondary) / 255f, android.graphics.Color.blue(wave.secondary) / 255f)
    }

    /**
     * While the player animates (or is open), the wave covers a large card and was the
     * costliest part of each frame. Render it once at reduced resolution; the glass then
     * samples this soft glow instead of re-evaluating every strand per full-res pixel.
     */
    private fun renderWaveTexture() {
        waveTexReady = false
        val panel = panels[0]
        val program = waveProgram ?: return
        if (program.id == 0 || drawingPlayer.progress <= 0f || panel.right <= panel.left || waveAmount(panel) <= 0f) return
        val w = max(1, surfaceWidth / WAVE_DIV); val h = max(1, surfaceHeight / WAVE_DIV)
        if (waveFramebuffer == 0 || waveTexWidth != w || waveTexHeight != h) {
            if (waveFramebuffer != 0) { framebufferId[0] = waveFramebuffer; GLES30.glDeleteFramebuffers(1, framebufferId, 0) }
            if (waveTexture != 0) { textureId[0] = waveTexture; GLES20.glDeleteTextures(1, textureId, 0) }
            GLES20.glGenTextures(1, textureId, 0)
            waveTexture = textureId[0]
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
                waveFramebuffer = 0; waveTexture = 0
                waveProgram = null
                return
            }
            waveTexWidth = w; waveTexHeight = h
        }
        val sx = if (windowWidth > 0) surfaceWidth.toFloat() / windowWidth else 1f
        val sy = if (windowHeight > 0) surfaceHeight.toFloat() / windowHeight else 1f
        waveRect(panel, sx, sy)
        // The glass refracts wave rays up to its lens power beyond the rim; cover that reach.
        val reach = 50f * sx
        val l = min(panel.left * sx, waveRectScratch[0]) - reach
        val r = max(panel.right * sx, waveRectScratch[2]) + reach
        val t = min(panel.top * sy, waveRectScratch[1]) - reach
        val b = max(panel.bottom * sy, waveRectScratch[3]) + reach
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, waveFramebuffer)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        program.use()
        setWaveUniforms(program, panel)
        GLES20.glUniform4f(program.u("uWaveRect"), waveRectScratch[0], waveRectScratch[1], waveRectScratch[2], waveRectScratch[3])
        GLES20.glUniform2f(program.u("uScreen"), surfaceWidth.toFloat(), surfaceHeight.toFloat())
        GLES20.glUniform1f(program.u("uWaveDiv"), WAVE_DIV.toFloat())
        bindQuad(program, l / surfaceWidth * 2f - 1f, 1f - b / surfaceHeight * 2f,
            r / surfaceWidth * 2f - 1f, 1f - t / surfaceHeight * 2f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        bindTexture(WAVE_UNIT, waveTexture)
        waveTexReady = true
    }

    /** Stable pseudo-random value in [0, 1) for one property of one opening. */
    private fun playerRandom(seed: Float, salt: Int): Float {
        val v = kotlin.math.sin(seed * 91.7f + salt * 12.9898f) * 43758.547f
        return v - kotlin.math.floor(v)
    }

    /** One edge's growth for this opening: its own start and finish, always reaching 1. */
    private fun playerEdge(player: MusicPlayerFrame, salt: Int, from: Float, to: Float, t: Float): Float {
        val lead = (playerRandom(player.seed, salt) - .5f) * .16f
        val tail = (playerRandom(player.seed, salt + 3) - .5f) * .10f
        return LiquidMotion.smooth(from + lead, min(.98f, to + tail), t)
    }

    /**
     * Three orbs [x, y, rx, ry] x3 in root pixels: the digit streams fly to them, and
     * the pill then takes each in. Lanes, timing and size differ every opening.
     */
    private fun playerOrbs(player: MusicPlayerFrame, clockY: Float, t: Float): FloatArray {
        val d = displayDensity
        val seed = player.seed * 6.2831855f
        val centreX = (player.expandedLeft + player.expandedRight) * .5f
        val half = (player.right - player.left) * .5f
        // They land on the card's bottom edge as it drips downward and are absorbed
        // there, never inside: overlapping glass interiors make a dark lens.
        val edge = player.bottom + (player.expandedBottom - player.bottom) * playerEdge(player, 21, .10f, PLAYER_HANDOFF, t)
        val out = FloatArray(12)
        for (i in 0..2) {
            val lane = (i - 1) * .48f + (playerRandom(player.seed, i + 1) - .5f) * .22f
            val radius0 = 15f * d * (.8f + .4f * playerRandom(player.seed, i + 13))
            val rise = LiquidMotion.smooth(0f, CLOCK_HANDOFF - .02f - playerRandom(player.seed, i + 7) * .06f, t)
            val begin = CLOCK_HANDOFF + playerRandom(player.seed, 50 + i) * .04f
            val absorb = LiquidMotion.smooth(begin, begin + .12f, t)
            val sway = kotlin.math.sin(t * 8.5f + seed + i * 1.9f).toFloat() * 10f * d * kotlin.math.sin(rise * Math.PI).toFloat()
            val radius = radius0 * (1f - absorb * .95f)
            // Track the shrinking radius so an orb stays pinned to the edge while it is
            // drawn in, rather than detaching into a stray droplet.
            val meetY = edge + radius * .6f + kotlin.math.abs(lane) * 4f * d * (1f - absorb)
            val stretch = (1f + kotlin.math.sin(rise * Math.PI).toFloat() * .9f) *
                (1f + .08f * kotlin.math.sin(t * 13f + seed * 2.3f + i).toFloat())
            out[i * 4] = centreX + half * lane + sway
            out[i * 4 + 1] = clockY + (meetY - clockY) * rise
            out[i * 4 + 2] = radius / stretch
            out[i * 4 + 3] = radius * stretch
        }
        return out
    }

    private fun drawPanel(panel: GlassPanel) {
        val playerClock = panel === panels[1] && drawingPlayer.progress > 0f
        if (playerClock && drawingPlayer.progress >= CLOCK_HANDOFF) return
        val clockTransfer = if (playerClock) (drawingPlayer.progress / .30f).coerceIn(0f, 1f) * .43f else panel.clockTransfer
        if (drawPanelAsset(panel)) return
        val patchedHost = panel.musicHost && drawPanelAsset(panel, hostBase = true)
        val program = if (panel.musicHost) musicProgram else if (panel === panels[3]) musicBeadProgram else if (panel.widgetTransfer >= 0f) {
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
                    val orbs = playerOrbs(drawingPlayer, cy / sy, drawingPlayer.progress)
                    clockSinkX = orbs[4] * sx
                    clockSinkY = orbs[5] * sy
                    clockState.core[0] = orbs[6] * sx
                    clockState.core[1] = orbs[7] * sy
                    clockState.core[2] = min(clockState.core[0], clockState.core[1])
                    // Each digit group streams to its own orb along the pill's underside.
                    for (i in 0..2) {
                        clockState.targets[i * 4] = orbs[i * 4] * sx
                        clockState.targets[i * 4 + 1] = orbs[i * 4 + 1] * sy
                        clockState.targets[i * 4 + 2] = min(orbs[i * 4 + 2] * sx, orbs[i * 4 + 3] * sy)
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
                    if (drawingPlayer.progress >= .30f) {
                        unionL = clockSinkX - clockState.core[0] - corePad
                        unionR = clockSinkX + clockState.core[0] + corePad
                        unionT = clockSinkY - clockState.core[1] - corePad
                        unionB = clockSinkY + clockState.core[1] + corePad
                    }
                }
            }
            previousClockTransfer = clockTransfer
        }
        program.use()
        setWaveUniforms(program, panel)
        GLES20.glUniform1f(program.u("uWaveTexOn"), if (panel === panels[0] && waveTexReady) 1f else 0f)
        GLES20.glUniform1f(program.u("uWaveReveal"),
            if (panel === panels[0] && drawingPlayer.progress <= 0f && waveReveal < NO_REVEAL_LIMIT) waveReveal * sx else NO_REVEAL_LIMIT)
        if (panel.musicHost) {
            GLES20.glUniform4f(program.u("uMusicDrop"), panel.musicX * sx, panel.musicY * sy,
                panel.musicHalfWidth * sx, panel.musicHalfHeight * sy)
            GLES20.glUniform1f(program.u("uMusicJoin"), panel.musicJoin * sx)
            for (e in 0..1) {
                val o = e * 4
                extraScratch[o] = panel.musicExtra[o] * sx; extraScratch[o + 1] = panel.musicExtra[o + 1] * sy
                extraScratch[o + 2] = panel.musicExtra[o + 2] * sx; extraScratch[o + 3] = panel.musicExtra[o + 3] * sy
            }
            GLES20.glUniform4fv(program.u("uMusicExtra"), 2, extraScratch, 0)
        }
        GLES20.glUniform4f(program.u("uTransfer"), panel.widgetTransfer,
            widgetState.parameters[1], widgetState.parameters[2], widgetState.parameters[3])
        if (panel.widgetTransfer >= 0f) {
            GLES20.glUniform4fv(program.u("uMergeDrops[0]"), 3, widgetState.drops, 0)
            GLES20.glUniform4fv(program.u("uMergeModes[0]"), 3, widgetState.modes, 0)
        }
        GLES20.glUniform2f(program.u("uClockSink"), clockSinkX, clockSinkY)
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
        GLES20.glUniform1f(program.u("uClockMaterial"), if (panel === panels[0] || panel === panels[2]) 1f else 0f)
        GLES20.glUniform1f(program.u("uMaskAmount"), panel.maskAmount)
        GLES20.glUniform1f(program.u("uDriftScale"), sx)
        GLES20.glUniform1f(program.u("uMaskRange"), ClockDistanceField.RANGE_PX * sx)
        val maskScale = (maskRight - maskLeft) * sx / max(1, currentMask?.distance?.width ?: 1)
        GLES20.glUniform1f(program.u("uClockStrokeRadius"), (currentMask?.strokeRadiusPx ?: 20f) * maskScale)
        GLES20.glUniform4f(program.u("uMaskRect"), maskLeft * sx, maskTop * sy,
            (maskRight - maskLeft) * sx, (maskBottom - maskTop) * sy)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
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
            backdropDirty = true
            loggedAssets = 0
        }
        val nextMask = pendingMask.getAndSet(null)
        val field = nextMask ?: if (maskTexture == 0) currentMask else null
        if (field != null) {
            backdropDirty = true
            maskTexture = upload(field.distance, maskTexture, liquidLevels = true)
            normalsTexture = upload(field.normals, normalsTexture, liquidLevels = true)
            if (currentMask !== field) currentMask?.recycle()
            currentMask = field
        }
        val nextWallpaper = pendingWallpaper.getAndSet(null)
        val wallpaper = nextWallpaper ?: if (sharpTexture == 0) currentWallpaper else null
        if (wallpaper != null) {
            backdropDirty = true
            sharpTexture = upload(wallpaper.sharp, sharpTexture)
            blurTexture = upload(wallpaper.blurred, blurTexture)
            textureWidth = wallpaper.sharp.width
            textureHeight = wallpaper.sharp.height
            currentWallpaper = wallpaper
        }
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
        const val MAX_PANELS = 4
        private const val WAVE_DIV = 3
        private const val NO_REVEAL_LIMIT = 1e9f
        private const val WAVE_UNIT = 5
        /** Player opening progress where the clock pool joins the pill's own shape. */
        private const val PLAYER_HANDOFF = .55f
        /** Progress where the clock's melt has reached the pill and becomes part of it. */
        private const val CLOCK_HANDOFF = .30f
        /** Distance in dp at which separate glass starts to bridge, like Apple's container spacing. */
        private const val GLASS_SPACING = 40f

        private fun musicFragment(): String {
            var source = standardFragment().replace("uniform vec4 uInputShape;",
                "uniform vec4 uInputShape;\nuniform vec4 uMusicDrop;\nuniform float uMusicJoin;\nuniform vec4 uMusicExtra[2];")
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end, """
vec3 evaluateSurface(vec2 p) {
    vec2 centre = 0.5 * (uRect.xy + uRect.zw);
    vec2 halfSize = 0.5 * (uRect.zw - uRect.xy);
    vec3 host = roundedSurface(p - centre, halfSize, uShape.x);
    vec2 dropSize = max(uMusicDrop.zw, vec2(1.0));
    vec3 drop = roundedSurface(p - uMusicDrop.xy, dropSize, min(dropSize.x, dropSize.y));
    vec3 shape = liquidUnion(host, drop, max(uMusicJoin, 0.01));
    for (int i = 0; i < 2; ++i) {
        vec4 extra = uMusicExtra[i];
        if (extra.z <= 0.5) continue;
        vec2 extraSize = max(extra.zw, vec2(1.0));
        shape = liquidUnion(shape, roundedSurface(p - extra.xy, extraSize, min(extraSize.x, extraSize.y)), max(uMusicJoin, 0.01));
    }
    return shape;
}
""")
            source = source.replace("    vec2 local = px - centre;", """
    float beadOptics = smoothstep(uRect.z - 12.0 * uDriftScale, uRect.z + 12.0 * uDriftScale, px.x);
    centre = mix(centre, uMusicDrop.xy, beadOptics);
    halfSize = mix(halfSize, max(uMusicDrop.zw, vec2(1.0)), beadOptics);
    vec2 local = px - centre;
""")
            // Specialize away clock/card branches instead of evaluating their uniform gates.
            return source.replace("uShape.y", "0.0")
                .replace("uniform float uClockMaterial;", "")
                .replace("uClockMaterial", "(1.0 - beadOptics)")
        }

        private fun musicBeadFragment(): String {
            var source = standardFragment().replace("uShape.y", "0.0")
                .replace("uniform float uClockMaterial;", "").replace("uClockMaterial", "0.0")
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end, """
vec3 evaluateSurface(vec2 p) {
    return roundedSurface(p - 0.5 * (uRect.xy + uRect.zw), 0.5 * (uRect.zw - uRect.xy), uShape.x);
}
""")
            return source
        }
        // Separate linked programs let the TV's GPU eliminate unused clock/flow
        // branches and registers during the larger widget handoff.
        /** The music wave alone, evaluated at 1/WAVE_DIV resolution into a float texture. */
        private fun waveFragment(): String {
            val start = GLASS_FRAGMENT_SRC.indexOf("vec4 siriWaveAt(vec2 scene) {")
            val end = GLASS_FRAGMENT_SRC.indexOf("// Distance and analytic derivative travel together.", start)
            return "#version 300 es\nprecision highp float;\nout vec4 fragColor;\n" +
                "uniform vec4 uWave;\nuniform vec4 uWaveRect;\nuniform vec2 uWavePulse;\nuniform float uPlayerMaterial;\n" +
                "uniform vec3 uWaveColor, uWaveSecondary;\nuniform vec2 uScreen;\nuniform float uWaveDiv;\n" +
                GLASS_FRAGMENT_SRC.substring(start, end) + WAVE_MAIN
        }

        private const val WAVE_MAIN = """
void main() {
    vec2 px = vec2(gl_FragCoord.x * uWaveDiv, uScreen.y - gl_FragCoord.y * uWaveDiv);
    float waveBlend = smoothstep(0.35, 0.65, uPlayerMaterial);
    vec4 wave;
    if (waveBlend >= 1.0) wave = siriWaveAt(px);
    else {
        wave = tinyWaveAt(px, vec2(0.0));
        if (waveBlend > 0.0) wave = mix(wave, siriWaveAt(px), waveBlend);
    }
    fragColor = wave;
}
"""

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
                "uniform vec4 uInputShape;\nuniform vec4 uClockCore;\nuniform float uClockProgress;\nuniform vec2 uClockSink;")
            val start = source.indexOf("vec3 evaluateSurface(")
            val end = source.indexOf("void main()", start)
            source = source.replaceRange(start, end, CLOCK_WIDGET_SURFACE)
            val optics = source.indexOf("    if (uShape.y > 0.5 && uInputs.x > 0.0) {")
            val opticsEnd = source.indexOf("    vec2 local = px - centre;", optics)
            source = source.replaceRange(optics, opticsEnd,
                "    halfSize = max(uClockCore.xy, vec2(1.0));\n    centre = mix(centre, uClockSink, smoothstep(0.20, 0.43, uClockProgress));\n")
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
    vec3 box = roundedSurface(p - uClockSink, halfSize, min(uClockCore.z, metric));
    vec3 pool = mix(ellipse, box, smoothstep(0.56, 1.0, uClockProgress));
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
void main() {
    vec2 px = vec2(gl_FragCoord.x, uScreen.y - gl_FragCoord.y);
    vec4 color = texture(uAsset, (px - uAssetRect.xy) / uAssetRect.zw);
    // Android bitmap uploads contain premultiplied colour; the shared blend expects straight alpha.
    fragColor = vec4(color.rgb / max(color.a, 0.0001), color.a);
}
"""
        private const val WALLPAPER_FRAGMENT_SRC = """#version 300 es
precision highp float;
out vec4 fragColor;
uniform sampler2D uSharp;
uniform vec2 uScreen;
uniform vec4 uCrop;
float screenShade(float y) {
    float top = (166.0 / 255.0) * (1.0 - clamp(y / 0.28, 0.0, 1.0));
    float bottom = (194.0 / 255.0) * clamp((y - 0.58) / 0.42, 0.0, 1.0);
    return 1.0 - top - bottom;
}
void main() {
    vec2 px = vec2(gl_FragCoord.x, uScreen.y - gl_FragCoord.y);
    fragColor = vec4(texture(uSharp, (px - uCrop.xy) / uCrop.zw).rgb * screenShade(px.y / uScreen.y), 1.0);
}
"""
        private const val GLASS_FRAGMENT_SRC = """#version 300 es
precision highp float;
out vec4 fragColor;
uniform sampler2D uSharp, uBlur, uMask, uNormals;
uniform vec4 uWave;
uniform vec4 uWaveRect;
uniform sampler2D uWaveTex;
uniform float uWaveTexOn;
uniform float uWaveReveal;
uniform vec2 uWavePulse;
uniform float uPlayerMaterial;
uniform vec3 uWaveColor, uWaveSecondary;
uniform vec2 uScreen;
uniform vec4 uCrop, uRect, uTrail, uMaskRect;
uniform vec2 uShape;
uniform float uClockStrokeRadius;
uniform float uClockMaterial;
uniform vec4 uInputs, uClockGroups;
uniform vec2 uClockAnchors[3];
uniform vec4 uInputShape;
uniform vec4 uTransfer, uMergeDrops[3], uMergeModes[3];
uniform vec4 uInputReceivers[3], uInputStreams[3];
uniform vec4 uInputModes[3], uInputBounds[3];
uniform float uFlow, uMaskAmount, uMaskRange;
uniform float uDriftScale;

float screenShade(float y) {
    float top = (166.0 / 255.0) * (1.0 - clamp(y / 0.28, 0.0, 1.0));
    float bottom = (194.0 / 255.0) * clamp((y - 0.58) / 0.42, 0.0, 1.0);
    return 1.0 - top - bottom;
}
vec2 texUv(vec2 p) { return (p - uCrop.xy) / uCrop.zw; }
// The ribbons are part of the scene UNDER the lens. Sample at the same refracted
// coordinates as the wallpaper, before frost, rim illumination and glass shading.
// Spindle-light profile adapted from Neel Dedkawala's MIT-licensed independent
// Siri recreation. See assets/licenses/siri-wave-reference.txt. The source stays
// behind the existing glass; artwork colors and live vocal/bass bands are ours.
// Spindle-light profile adapted from Neel Dedkawala's MIT-licensed independent
// Siri recreation. See assets/licenses/siri-wave-reference.txt. The source stays
// behind the existing glass; artwork colors and live vocal/bass bands are ours.
vec4 siriWaveAt(vec2 scene) {
    vec2 size = max(uWaveRect.zw - uWaveRect.xy, vec2(1.0));
    vec2 centre = (uWaveRect.xy + uWaveRect.zw) * 0.5;
    float nx = (scene.x - uWaveRect.x) / size.x;
    float x = clamp(nx, 0.0, 1.0);
    // The tiny pill (uPlayerMaterial 0) is long and short: a broader envelope and
    // a full cycle give two travelling bumps instead of one central swell.
    float compact = 1.0 - uPlayerMaterial;
    float envelope = pow(max(sin(x * 3.14159265), 0.0), mix(2.8, 1.3, compact));
    float fade = smoothstep(0.0, 0.08, nx) * (1.0 - smoothstep(0.92, 1.0, nx));
    float y = (scene.y - centre.y) / size.y;
    vec3 primary = max(uWaveColor, vec3(0.02));
    vec3 secondary = max(uWaveSecondary, vec3(0.02));
    primary *= max(1.0, 0.85 / max(max(primary.r, primary.g), primary.b));
    secondary *= max(1.0, 0.85 / max(max(secondary.r, secondary.g), secondary.b));
    vec3 light = vec3(0.0);
    float density = 0.0;
    float intersections = 0.0;
    for (int layer = 0; layer < 3; ++layer) {
        float i = float(layer);
        float band = mix(uWave.x, uWave.w, i * 0.5);
        float hit = smoothstep(0.15, 0.85, band);
        float layerWeight = layer == 1 ? 0.72 : (layer == 0 ? 1.30 : 1.22);
        float harmonic = 1.0 + 0.12 * sin(uWave.y * 1.5 + i * 1.3);
        float amplitude = (0.018 + hit * 0.22) * envelope * layerWeight * harmonic * mix(1.0, 2.6, compact);
        float phase = (x - 0.5) * mix(3.2, 6.6, compact) - uWave.y * 2.7 - i * 1.4;
        float crest = sin(phase);
        float waveY = crest * amplitude;
        float distance = abs(y + waveY);
        float thickness = max(0.7 / size.y, (0.010 + hit * 0.019) * envelope * layerWeight * 1.30 * mix(1.0, 1.45, compact));
        // A filled luminous body with a power-law falloff, rather than a line
        // outline or Gaussian thread. Layer intersections naturally fuse in light.
        float fieldBase = clamp(thickness / (distance + thickness * 0.32), 0.0, 1.0);
        float field = fieldBase * sqrt(fieldBase) * fade;
        // On a rising audio swell the light forks through the middle: the original
        // crest climbs while a slightly divergent branch holds the flowing course.
        // Both paths share the spindle envelope, so their tips always rejoin.
        float courseY = crest * (0.008 + hit * 0.018) * envelope * layerWeight
            + sin((x - 0.5) * 2.0 + uWave.y * 0.8 + i * 0.4) * envelope * 0.008;
        float courseDistance = abs(y + courseY);
        float courseThickness = thickness * 0.85;
        float courseBase = clamp(courseThickness / (courseDistance + courseThickness * 0.32), 0.0, 1.0);
        float courseField = courseBase * sqrt(courseBase) * fade;
        float fork = smoothstep(0.12, 0.55, hit) * smoothstep(0.15, 0.65, crest);
        // Max keeps a joining branch from doubling the brightness into white fog.
        field = max(field, courseField * fork * 0.85);
        vec3 tint = mix(primary, secondary, i * 0.5);
        float luminance = dot(tint, vec3(0.2126, 0.7152, 0.0722));
        tint = clamp(tint + (tint - vec3(luminance)) * 0.28, 0.0, 1.0);
        light += field * tint;
        density += field;
        intersections += 1.0 - smoothstep(thickness, thickness * 2.2, distance);
    }
    float fusion = smoothstep(2.2, 3.0, density) * smoothstep(2.2, 2.9, intersections);
    light = mix(light, vec3(2.4), fusion * 0.45);
    // Emit light through the lens; do not average the colors into a grey ribbon.
    return vec4(light * 0.48 * uWave.z, min(density * 0.08, 0.24) * uWave.z);
}
// Tiny player only. Four staggered strands, additive light and per-strand edge dispersion follow
// the reference; edgeShift is the bevel's outward bend, so each strand refracts a
// little differently there and fringes into separate colors against the glass.
vec4 tinyWaveAt(vec2 scene, vec2 edgeShift) {
    vec2 size = max(uWaveRect.zw - uWaveRect.xy, vec2(1.0));
    vec2 centre = (uWaveRect.xy + uWaveRect.zw) * 0.5;
    // The tiny pill (uPlayerMaterial 0) is long and short: a broader envelope and
    // a full cycle give two travelling bumps instead of one central swell.
    float compact = 1.0 - uPlayerMaterial;
    vec3 primary = max(uWaveColor, vec3(0.02));
    vec3 secondary = max(uWaveSecondary, vec3(0.02));
    primary *= max(1.0, 0.85 / max(max(primary.r, primary.g), primary.b));
    secondary *= max(1.0, 0.85 / max(max(secondary.r, secondary.g), secondary.b));
    vec3 light = vec3(0.0);
    float density = 0.0;
    float intersections = 0.0;
    for (int layer = 0; layer < 4; ++layer) {
        float i = float(layer);
        vec2 point = scene - edgeShift * (i - 1.5);
        float nx = (point.x - uWaveRect.x) / size.x;
        float x = clamp(nx, 0.0, 1.0);
        float envelope = pow(max(sin(x * 3.14159265), 0.0), mix(2.8, 1.3, compact));
        float fade = smoothstep(0.0, 0.08, nx) * (1.0 - smoothstep(0.92, 1.0, nx));
        float y = (point.y - centre.y) / size.y;
        // Outer strands lead vocals, inner strands follow bass; strong/weak pairs
        // alternate so the bundle braids instead of moving as one line.
        float band = mix(uWave.x, uWave.w, i / 3.0);
        // The steady level only sets a base; jumps above the recent level (beats,
        // vocal entries) drive the height, so the strands answer the rhythm.
        float lift = mix(uWavePulse.x, uWavePulse.y, i / 3.0);
        float hit = clamp(smoothstep(0.15, 0.85, band) * 0.35 + lift, 0.0, 1.0);
        float ampWeight = layer == 0 ? 1.30 : (layer == 1 ? 0.70 : (layer == 2 ? 1.22 : 0.72));
        float thickWeight = layer == 0 ? 1.35 : (layer == 1 ? 0.72 : (layer == 2 ? 1.30 : 0.75));
        float stagger = layer == 0 ? 0.0 : (layer == 1 ? 1.56 : (layer == 2 ? 3.08 : 4.72));
        float harmonic = 1.0 + 0.12 * sin(uWave.y * 1.5 + i * 1.3);
        // A resting swell keeps every strand moving between beats, and a slow
        // per-strand swell travels along the pill so no stretch lies flat.
        float breathe = 0.72 + 0.28 * sin(x * 4.4 - uWave.y * 1.1 + i * 2.1);
        float amplitude = (mix(0.018, 0.045, compact) + hit * 0.145 + lift * lift * 0.045) * envelope * ampWeight * harmonic
            * mix(1.0, 2.6, compact) * mix(1.0, breathe, compact);
        float phase = (x - 0.5) * mix(3.2, 6.6, compact) - uWave.y * 2.7 - stagger - lift * 1.2;
        // A shorter counter-travelling ripple moves the nodes, so the shape keeps
        // changing along its whole length instead of sliding as one fixed curve.
        float ripple = sin((x - 0.5) * 11.0 + uWave.y * 1.9 + stagger * 0.7);
        float crest = sin(phase) + ripple * 0.42 * compact * (0.5 + lift * 0.9);
        float waveY = crest * amplitude;
        float distance = abs(y + waveY);
        float thickness = max(0.7 / size.y, (0.010 + hit * 0.019) * envelope * thickWeight * 1.30 * mix(1.0, 2.6, compact));
        // A filled luminous body with a power-law falloff, rather than a line
        // outline or Gaussian thread. Layer intersections naturally fuse in light.
        float fieldBase = clamp(thickness / (distance + thickness * 0.32), 0.0, 1.0);
        float field = fieldBase * sqrt(fieldBase) * fade;
        // On a rising audio swell the light forks through the middle: the original
        // crest climbs while a slightly divergent branch holds the flowing course.
        // Both paths share the spindle envelope, so their tips always rejoin.
        float courseY = crest * (0.008 + hit * 0.018) * envelope * ampWeight
            + sin((x - 0.5) * 2.0 + uWave.y * 0.8 + i * 0.4) * envelope * 0.008;
        float courseDistance = abs(y + courseY);
        float courseThickness = thickness * 0.85;
        float courseBase = clamp(courseThickness / (courseDistance + courseThickness * 0.32), 0.0, 1.0);
        float courseField = courseBase * sqrt(courseBase) * fade;
        float fork = smoothstep(0.12, 0.55, hit) * smoothstep(0.15, 0.65, crest);
        // Max keeps a joining branch from doubling the brightness into white fog.
        field = max(field, courseField * fork * 0.85);
        vec3 tint = mix(primary, secondary, i / 3.0);
        float luminance = dot(tint, vec3(0.2126, 0.7152, 0.0722));
        tint = clamp(tint + (tint - vec3(luminance)) * 0.12, 0.0, 1.0);
        light += field * tint;
        density += field;
        intersections += 1.0 - smoothstep(thickness, thickness * 2.2, distance);
    }
    // Only where three or more strands cross does the light burn to a white core.
    float fusion = smoothstep(2.6, 3.6, density) * smoothstep(2.6, 3.4, intersections);
    light = mix(light, vec3(2.4), fusion * 0.12);
    // Mostly additive: the strands glow on top of the glass instead of tinting it.
    light *= 0.80 + 0.40 * max(uWavePulse.x, uWavePulse.y);
    // A brighter heart in the middle of the pill, falling off toward the tips.
    float fromCentre = (scene.x - centre.x) / (size.x * 0.22);
    light *= 1.0 + 0.35 * exp(-fromCentre * fromCentre);
    // Where thick strands stack, compress brightness instead of letting the sum
    // clip to white: the overlap stays the album colors and the title stays legible.
    light /= 1.0 + max(density - 1.2, 0.0) * 0.55;
    return vec4(light * 0.58 * uWave.z, min(density * 0.05, 0.18) * uWave.z);
}
// Distance and analytic derivative travel together. One evaluation replaces the
// five full shape evaluations previously needed for finite-difference normals.
vec3 roundedSurface(vec2 p, vec2 halfSize, float radius) {
    vec2 q = abs(p) - halfSize + radius;
    vec2 outside = max(q, vec2(0.0));
    float lengthOutside = length(outside);
    float distance = min(max(q.x, q.y), 0.0) + lengthOutside - radius;
    vec2 gradient = lengthOutside > 0.0001 ? outside / lengthOutside
        : (q.x > q.y ? vec2(1.0, 0.0) : vec2(0.0, 1.0));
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
    vec2 px = vec2(gl_FragCoord.x, uScreen.y - gl_FragCoord.y);
    vec3 surface = evaluateSurface(px);
    float dist = surface.x;
    // Culling envelopes return a large positive distance. Their derivative jumps
    // must never widen coverage enough to expose a rectangular drawing boundary.
    float antialias = clamp(fwidth(dist) * 0.75, 0.85, max(0.85, 2.0 * uDriftScale));
    float cover = 1.0 - smoothstep(-antialias, antialias, dist);
    if (cover <= 0.0) discard;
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
    // One optical recipe for the clock, navigation pill, dock, and expanded widget.
    // Scale only the bevel to fit each silhouette rather than changing the material.
    float panelBand = min(uShape.x * 1.6, min(halfSize.x, halfSize.y) * mix(0.92, 0.68, card));
    float band = mix(panelBand, 30.0 * uDriftScale, clockMaterial);
    // Each side gets a round optical shoulder. The strongest bend sits 20% of
    // the full thickness inward (0.4 of its half-width), then fades before the
    // centre ridge where opposing normals used to produce a pointed seam.
    float opticalRadius = mix(min(halfSize.x, halfSize.y), max(uClockStrokeRadius, 1.0), clock);
    opticalRadius = mix(opticalRadius, min(halfSize.x, halfSize.y) * 0.58, uPlayerMaterial);
    float edgeDepth = clamp(-dist / max(opticalRadius, 1.0), 0.0, 1.0);
    float rim = 1.0 - edgeDepth;
    float roundedBend = smoothstep(0.0, 0.4, edgeDepth) * (1.0 - smoothstep(0.4, 1.0, edgeDepth));
    // A curved clear lens: the sharp backdrop bends strongly in the bevel, then
    // relaxes inside the glass. Blurring that sample would erase the refraction.
    float flex = sin(progress * 3.14159265) * card;
    float lensPower = min(mix(48.0, 30.0, gentleBody) * uDriftScale, band * 1.65) * (1.0 + flex * 0.12) * mix(1.0, 1.55, uPlayerMaterial);
    vec2 nd = local / halfSize;
    float warp = (1.0 + 0.12 * min(dot(nd, nd) * 0.5, 1.0)) / 1.06;
    vec2 refracted = centre + local * warp + normal * lensPower * roundedBend;
    vec2 uv = texUv(refracted);
    vec3 clearGlass = texture(uSharp, uv).rgb;
    // Subtle spectral separation only at the bevel.
    vec2 dispersion = normal * roundedBend * 1.15 * uDriftScale / uCrop.zw;
    clearGlass.r = texture(uSharp, uv + dispersion).r;
    clearGlass.b = texture(uSharp, uv - dispersion).b;
    vec3 blurred = texture(uBlur, uv).rgb;
    if (uWave.z > 0.0) {
        // The Siri recreation bends wave rays toward the interior at the edge.
        // This pulls the centre light into BOTH optical shoulders without forcing
        // the source to wander wildly or stretching its glow into a foggy sheet.
        // The tiny and large players share this one wave. The thin pill keeps its
        // plain refraction; the inward bend is too strong for its short bevel.
        // roundedBend falls to zero at the rim, which parked the large player's
        // reflection about a quarter of the way in. Its wave rays keep bending all
        // the way out, so the light reaches the very top and bottom of the glass.
        float rimBend = 1.0 - smoothstep(0.4, 1.0, edgeDepth);
        vec2 wavePoint = mix(refracted, centre + local * warp - normal * lensPower * rimBend, uPlayerMaterial);
        // The large player keeps its own wave; the tiny pill has its own tuning.
        vec4 wave;
        // Only one wave is evaluated outside a short crossfade; both together were
        // the most expensive frames of the opening.
        float waveBlend = smoothstep(0.35, 0.65, uPlayerMaterial);
        if (uWaveTexOn > 0.5) wave = texture(uWaveTex, vec2(wavePoint.x, uScreen.y - wavePoint.y) / uScreen);
        else if (waveBlend >= 1.0) wave = siriWaveAt(wavePoint);
        else {
            wave = tinyWaveAt(wavePoint, normal * roundedBend * 5.0 * uDriftScale);
            if (waveBlend > 0.0) wave = mix(wave, siriWaveAt(wavePoint), waveBlend);
        }
        // While the selector glides out, the light exists only behind (left of) it.
        wave *= 1.0 - smoothstep(uWaveReveal - 90.0 * uDriftScale, uWaveReveal, px.x);
        // Luminous artwork color retains its hue under the top wallpaper scrim.
        float exposure = max(screenShade(centre.y / uScreen.y), 0.2);
        clearGlass = clearGlass * (1.0 - wave.a) + wave.rgb / exposure;
        blurred = blurred * (1.0 - wave.a) + wave.rgb / exposure;
    }
    // One additional10 percentage points of frost across every live glass variant.
    // Stationary PNGs are re-exported from this same recipe.
    float frost = clamp(mix(mix(0.40, mix(0.22, 0.20, clock), card), 0.20, uClockMaterial) + 0.10, 0.0, 1.0);
    vec3 color = mix(clearGlass, blurred, frost);
    // A slight clear dimming supports white navigation labels without a grey fill.
    color *= mix(0.94, 1.0, clockMaterial);
    float shadow = pow(rim, 3.0) * 0.20;
    color *= 1.0 - shadow;
    // A soft illuminated body and broad bevel make the lens visible over a quiet photo.
    color = mix(color, vec3(0.93, 0.96, 1.0), mix(0.075, 0.018, gentleBody));
    float light = dot(normal, normalize(vec2(-0.65, -0.76)));
    float highlight = pow(max(light, 0.0), 2.0);
    float edge = 1.0 - smoothstep(0.6, 2.0 * uDriftScale, abs(dist));
    float reflection = 0.24 + highlight * 0.58;
    color = mix(color, vec3(1.0), edge * reflection);
    color += vec3(0.10, 0.11, 0.12) * highlight * pow(rim, 5.0);
    color += vec3(0.14, 0.15, 0.17) * highlight * pow(rim, 2.0) * (1.0 - gentleBody);
    // Keep both pills evenly exposed instead of adding a sun-like top wash.
    float shade = mix(screenShade(px.y / uScreen.y), screenShade(centre.y / uScreen.y), uClockMaterial);
    fragColor = vec4(color * shade, cover);
}
"""
    }
}
