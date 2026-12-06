package com.carter.glasslauncher.ui.view

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.media.audiofx.Visualizer
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlin.math.*

/** Audio/color driver for the refracted GL ribbons; this view draws no overlay. */
class MusicWaveView(context: Context) : View(context) {
    var onAudioAccessMissing: (() -> Unit)? = null
    var onWaveFrame: ((com.carter.glasslauncher.gl.MusicWaveFrame) -> Unit)? = null
    private val origin = System.nanoTime()
    private var scope: CoroutineScope? = null
    private var colorJob: Job? = null
    private var artwork: Bitmap? = null
    private var accent = Color.rgb(70, 157, 225)
    private var targetAccent = accent
    private var secondary = Color.rgb(137, 111, 220)
    private var targetSecondary = secondary
    private var tertiary = Color.rgb(91, 204, 177)
    private var targetTertiary = tertiary
    @Volatile private var visualizer: Visualizer? = null
    @Volatile private var energy = 0f
    @Volatile private var bassEnergy = 0f
    @Volatile private var highEnergy = 0f
    private val bandLevels = FloatArray(3)
    private var highEnvelope = 0f
    private var slowHigh = 0f
    private var highPulse = 0f
    private var bassEnvelope = 0f
    @Volatile private var lastAudio = 0L
    private var envelope = 0f
    private var lastFrameNanos = 0L
    private var frameStep = 0.5f
    // Beat lift: how far each band jumps above its own recent level. The levels
    // themselves sit high most of the time, so the jump is what reads as rhythm.
    private var slowVocal = 0f
    private var slowBass = 0f
    private var vocalPulse = 0f
    private var bassPulse = 0f
    private var loggedSignal = false
    private var captureCount = 0
    private var running = false
    private var surfaceVisible = true
    private var nextCaptureAttempt = 0L
    private var captureStartedAt = 0L
    var playing = false
        set(value) { if (field != value) { field = value; updateRunning(); invalidate() } }
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            maintainAudioCapture()
            publishFrame()
            postOnAnimation(this)
        }
    }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; isFocusable = false }

    fun setArtwork(bitmap: Bitmap?) {
        if (artwork === bitmap) return
        artwork = bitmap
        extractColor()
    }

    private fun extractColor() {
        colorJob?.cancel()
        val source = artwork
        colorJob = scope?.launch {
            val next = withContext(Dispatchers.Default) {
                runCatching {
                    com.carter.glasslauncher.util.MusicArtworkPalette.extract(source)
                }.getOrElse { com.carter.glasslauncher.util.MusicArtworkPalette.extract(null) }
            }
            targetAccent = next[0]
            targetSecondary = next[1]
            targetTertiary = next[2]
            Log.i("MusicWaves", "Artwork ribbon colors=#%06X / #%06X / #%06X".format(
                next[0] and 0xFFFFFF, next[1] and 0xFFFFFF, next[2] and 0xFFFFFF))
            invalidate()
        }
    }

    private fun updateRunning() {
        val active = surfaceVisible && playing && isAttachedToWindow && isShown && windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()
        if (active == running) return
        running = active
        removeCallbacks(tick)
        if (active) { lastFrameNanos=0L; nextCaptureAttempt=0L; maintainAudioCapture(); postOnAnimation(tick) } else {
            releaseAudio()
            Log.i("MusicWaves", "Stopped: animation and audio capture released")
            energy = 0f; bassEnergy = 0f; highEnergy = 0f; lastAudio = 0L
            envelope = 0f; bassEnvelope = 0f; highEnvelope = 0f
            slowVocal = 0f; slowBass = 0f; slowHigh = 0f
            vocalPulse = 0f; bassPulse = 0f; highPulse = 0f
            onWaveFrame?.invoke(com.carter.glasslauncher.gl.MusicWaveFrame(
                color=accent, secondary=secondary, tertiary=tertiary))
        }
    }

    /** The home pill can be translated off-screen without a visibility callback. */
    fun setSurfaceVisible(visible: Boolean) {
        if (surfaceVisible==visible) return
        surfaceVisible=visible
        updateRunning()
    }

    /** Permission can arrive while already playing; reconnect without toggling playback. */
    fun refreshAudioCapture() {
        nextCaptureAttempt=0L
        if (running) maintainAudioCapture()
    }

    private fun releaseAudio() {
        val previous=visualizer
        visualizer=null
        energy=0f; bassEnergy=0f; highEnergy=0f; lastAudio=0L
        previous?.let { runCatching { it.enabled=false }; runCatching { it.release() } }
    }

    private fun maintainAudioCapture() {
        if (!running) return
        val now=SystemClock.elapsedRealtime()
        if (now<nextCaptureAttempt) return
        // Audio routes and the audio server can restart while a song keeps playing.
        // Retry missing/stale callbacks at most once per five seconds, only on screen.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            nextCaptureAttempt = now + 5_000L
            releaseAudio()
            onAudioAccessMissing?.invoke()
            return
        }
        if (visualizer != null && now - maxOf(captureStartedAt, lastAudio) < 2_000L) {
            nextCaptureAttempt = now + 1_000L
            return
        }
        nextCaptureAttempt = now + 5_000L
        releaseAudio()
        startAudio()
    }

    private fun startAudio() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i("MusicWaves", "Flow fallback: audio permission unavailable")
            return
        }
        var candidate: Visualizer? = null
        try {
            val capture = Visualizer(0)
            candidate = capture
            capture.captureSize = 1024.coerceIn(Visualizer.getCaptureSizeRange()[0], Visualizer.getCaptureSizeRange()[1])
            capture.scalingMode = Visualizer.SCALING_MODE_AS_PLAYED
            val status = capture.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(v: Visualizer, data: ByteArray, rate: Int) = Unit
                override fun onFftDataCapture(v: Visualizer, data: ByteArray, rate: Int) {
                    if (v !== visualizer) return
                    com.carter.glasslauncher.util.AudioBandLevels.measure(data, rate, bandLevels)
                    energy = bandLevels[0]
                    bassEnergy = bandLevels[1]
                    highEnergy = bandLevels[2]
                    lastAudio = SystemClock.elapsedRealtime()
                    if (++captureCount % 100 == 0) Log.i("MusicWaves", "Live bands: vocals=$energy bass=$bassEnergy highs=$highEnergy sampleRateMilliHz=$rate")
                    if (maxOf(energy, bassEnergy, highEnergy) > .01f && !loggedSignal) {
                        loggedSignal = true; Log.i("MusicWaves", "Live vocal-range, bass, and high-frequency FFT signal received")
                    }
                }
            }, minOf(20_000, Visualizer.getMaxCaptureRate()), false, true)
            check(status == Visualizer.SUCCESS)
            visualizer = capture
            capture.enabled = true
            captureStartedAt=SystemClock.elapsedRealtime()
            loggedSignal=false;captureCount=0
            Log.i("MusicWaves", "Output-mix visualizer enabled")
        } catch (error: Exception) {
            visualizer = null
            candidate?.let { runCatching { it.release() } }
            Log.i("MusicWaves", "Flow fallback: ${error.javaClass.simpleName}")
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        extractColor(); updateRunning()
    }
    override fun onDetachedFromWindow() {
        playing = false
        scope?.cancel(); scope = null
        super.onDetachedFromWindow()
    }
    override fun onVisibilityChanged(changedView: View, visibility: Int) { super.onVisibilityChanged(changedView, visibility); updateRunning() }
    override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); updateRunning() }
    /** Exponential attack/release uses elapsed time, including frames delayed by UI work. */
    private fun k(at33ms: Float): Float = 1f - (1f - at33ms).pow(frameStep)

    private fun publishFrame() {
        val nowNanos = System.nanoTime()
        frameStep = if (lastFrameNanos == 0L) 0.5f else
            ((nowNanos - lastFrameNanos) / 33_333_333f).coerceIn(0.03f, 3f)
        lastFrameNanos = nowNanos
        val time = (nowNanos - origin) / 1_000_000_000.0
        val live = visualizer != null && SystemClock.elapsedRealtime() - lastAudio < 600L
        // Missing capture keeps the shader's quiet flow, without inventing audio beats.
        val desired = if (live) energy else 0f
        envelope += (desired - envelope) * if (desired > envelope) k(.54f) else k(.16f)
        val bassDesired = if (live) bassEnergy else 0f
        bassEnvelope += (bassDesired - bassEnvelope) * if (bassDesired > bassEnvelope) k(.40f) else k(.12f)
        // Each ribbon follows only its own band, with independent attack/release
        // and transient accents. Missing capture leaves all three at quiet flow.
        val highDesired = if (live) highEnergy else 0f
        highEnvelope += (highDesired - highEnvelope) * if (highDesired > highEnvelope) k(.54f) else k(.16f)
        slowHigh += (highDesired - slowHigh) * k(.12f)
        val highLift = ((highDesired - slowHigh) * 7.2f).coerceIn(0f, 1f)
        highPulse += (highLift - highPulse) * if (highLift > highPulse) k(.65f) else k(.18f)
        slowVocal += (desired - slowVocal) * k(.12f)
        slowBass += (bassDesired - slowBass) * k(.12f)
        val vocalLift = ((desired - slowVocal) * 7.2f).coerceIn(0f, 1f)
        val bassLift = ((bassDesired - slowBass) * 7.2f).coerceIn(0f, 1f)
        vocalPulse += (vocalLift - vocalPulse) * if (vocalLift > vocalPulse) k(.65f) else k(.18f)
        bassPulse += (bassLift - bassPulse) * if (bassLift > bassPulse) k(.65f) else k(.18f)
        accent = Color.rgb(
            (Color.red(accent) + (Color.red(targetAccent) - Color.red(accent)) * k(.09f)).roundToInt(),
            (Color.green(accent) + (Color.green(targetAccent) - Color.green(accent)) * k(.09f)).roundToInt(),
            (Color.blue(accent) + (Color.blue(targetAccent) - Color.blue(accent)) * k(.09f)).roundToInt())
        secondary = Color.rgb(
            (Color.red(secondary) + (Color.red(targetSecondary) - Color.red(secondary)) * k(.09f)).roundToInt(),
            (Color.green(secondary) + (Color.green(targetSecondary) - Color.green(secondary)) * k(.09f)).roundToInt(),
            (Color.blue(secondary) + (Color.blue(targetSecondary) - Color.blue(secondary)) * k(.09f)).roundToInt())
        tertiary = Color.rgb(
            (Color.red(tertiary) + (Color.red(targetTertiary) - Color.red(tertiary)) * k(.09f)).roundToInt(),
            (Color.green(tertiary) + (Color.green(targetTertiary) - Color.green(tertiary)) * k(.09f)).roundToInt(),
            (Color.blue(tertiary) + (Color.blue(targetTertiary) - Color.blue(tertiary)) * k(.09f)).roundToInt())
        onWaveFrame?.invoke(com.carter.glasslauncher.gl.MusicWaveFrame(
            envelope, time.toFloat(), accent, alpha, secondary, bassEnvelope,
            vocalPulse, bassPulse, tertiary, highEnvelope, highPulse))
    }

}
