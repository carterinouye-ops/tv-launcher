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
import androidx.palette.graphics.Palette
import kotlinx.coroutines.*
import kotlin.math.*

/** Audio/color driver for the refracted GL ribbons; this view draws no overlay. */
class MusicWaveView(context: Context) : View(context) {
    var onWaveFrame: ((Float, Float, Int, Int, Float, Float, Float, Float) -> Unit)? = null
    private val origin = System.nanoTime()
    private var scope: CoroutineScope? = null
    private var colorJob: Job? = null
    private var artwork: Bitmap? = null
    private var accent = Color.rgb(70, 157, 225)
    private var targetAccent = accent
    private var secondary = Color.rgb(137, 111, 220)
    private var targetSecondary = secondary
    private var visualizer: Visualizer? = null
    @Volatile private var energy = 0f
    @Volatile private var bassEnergy = 0f
    private val bandLevels = FloatArray(2)
    private var bassEnvelope = 0f
    @Volatile private var lastAudio = 0L
    private var envelope = 0f
    // Beat lift: how far each band jumps above its own recent level. The levels
    // themselves sit high most of the time, so the jump is what reads as rhythm.
    private var slowVocal = 0f
    private var slowBass = 0f
    private var vocalPulse = 0f
    private var bassPulse = 0f
    private var loggedSignal = false
    private var captureCount = 0
    private var running = false
    var playing = false
        set(value) { if (field != value) { field = value; updateRunning(); invalidate() } }
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            publishFrame()
            postDelayed(this, TICK_MS)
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
                    val fallback = Color.rgb(70, 157, 225) to Color.rgb(137, 111, 220)
                    if (source == null || source.isRecycled) return@runCatching fallback
                    val palette = Palette.from(source).resizeBitmapArea(4096).maximumColorCount(24).generate()
                    // The most common color is usually the background: near-black or white on
                    // most covers, which the shader brightens into a muddy beige or gray. Score
                    // swatches by how much of the cover they cover AND how colorful they are.
                    fun score(swatch: Palette.Swatch): Float {
                        val (_, saturation, lightness) = swatch.hsl
                        val usable = 1f - (abs(lightness - .5f) / .42f).coerceIn(0f, 1f).pow(3)
                        return sqrt(swatch.population.toFloat()) * (.08f + saturation * saturation) * usable
                    }
                    val ranked = palette.swatches.sortedByDescending(::score)
                    val primary = ranked.firstOrNull()?.rgb ?: fallback.first
                    fun hueGap(color: Int): Float {
                        val a = FloatArray(3).also { Color.colorToHSV(primary, it) }[0]
                        val b = FloatArray(3).also { Color.colorToHSV(color, it) }[0]
                        return min(abs(a - b), 360f - abs(a - b)) / 180f
                    }
                    fun distance(color: Int): Float {
                        val r = (Color.red(color) - Color.red(primary)) / 255f
                        val g = (Color.green(color) - Color.green(primary)) / 255f
                        val b = (Color.blue(color) - Color.blue(primary)) / 255f
                        return r * r + g * g + b * b
                    }
                    // A visibly different color from the cover for the second strand; a
                    // single-color cover gets a lighter shade of the same family instead.
                    val alternate = ranked.drop(1).filter { distance(it.rgb) > .06f && it.hsl[1] > .18f && it.hsl[2] in 0.15f..0.85f }
                        .maxByOrNull { score(it) * (.35f + hueGap(it.rgb)) }
                        ?.rgb ?: Color.rgb((Color.red(primary) * .65f + 89f).toInt(),
                            (Color.green(primary) * .65f + 89f).toInt(), (Color.blue(primary) * .65f + 89f).toInt())
                    primary to alternate
                }.getOrDefault(Color.rgb(70, 157, 225) to Color.rgb(137, 111, 220))
            }
            targetAccent = next.first
            targetSecondary = next.second
            Log.i("MusicWaves", "Artwork colors=#%06X / #%06X".format(next.first and 0xFFFFFF, next.second and 0xFFFFFF))
            invalidate()
        }
    }

    private fun updateRunning() {
        val active = playing && isAttachedToWindow && isShown && windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()
        if (active == running) return
        running = active
        removeCallbacks(tick)
        if (active) { startAudio(); post(tick) } else {
            visualizer?.let { runCatching { it.enabled = false }; runCatching { it.release() } }
            visualizer = null
            Log.i("MusicWaves", "Stopped: animation and audio capture released")
            energy = 0f; bassEnergy = 0f; lastAudio = 0L; envelope = 0f; bassEnvelope = 0f
            slowVocal = 0f; slowBass = 0f; vocalPulse = 0f; bassPulse = 0f
            onWaveFrame?.invoke(0f, 0f, accent, secondary, 0f, 0f, 0f, 0f)
        }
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
                    com.carter.glasslauncher.util.AudioBandLevels.measure(data, rate, bandLevels)
                    energy = bandLevels[0]
                    bassEnergy = bandLevels[1]
                    lastAudio = SystemClock.elapsedRealtime()
                    if (++captureCount % 100 == 0) Log.i("MusicWaves", "Live bands: vocals=$energy bass=$bassEnergy sampleRateMilliHz=$rate")
                    if (maxOf(energy, bassEnergy) > .01f && !loggedSignal) {
                        loggedSignal = true; Log.i("MusicWaves", "Live vocal-range and bass FFT signal received")
                    }
                }
            }, minOf(20_000, Visualizer.getMaxCaptureRate()), false, true)
            check(status == Visualizer.SUCCESS)
            capture.enabled = true
            visualizer = capture
            Log.i("MusicWaves", "Output-mix visualizer enabled")
        } catch (error: Exception) {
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
    /** A per-tick easing factor tuned at 33 ms, rescaled so the 60 Hz tick feels the same. */
    private fun k(at33ms: Float): Float = 1f - sqrt(1f - at33ms)

    private fun publishFrame() {
        val time = (System.nanoTime() - origin) / 1_000_000_000.0
        val live = visualizer != null && SystemClock.elapsedRealtime() - lastAudio < 600L
        val desired = if (live) energy else (.23 + .09 * sin(time * 1.6)).toFloat()
        envelope += (desired - envelope) * if (desired > envelope) k(.80f) else k(.32f)
        val bassDesired = if (live) bassEnergy else (.23 + .09 * sin(time * 1.2 + 1.3)).toFloat()
        bassEnvelope += (bassDesired - bassEnvelope) * if (bassDesired > bassEnvelope) k(.85f) else k(.28f)
        // Tuned on live Spotify capture: a ~1/4 s baseline and a quick release let each
        // beat drop back before the next one, so the wave catches ~40 hits per 20 s
        // instead of ~23 held ones.
        slowVocal += (desired - slowVocal) * k(.12f)
        slowBass += (bassDesired - slowBass) * k(.12f)
        val vocalLift = ((desired - slowVocal) * 6.5f).coerceIn(0f, 1f)
        val bassLift = ((bassDesired - slowBass) * 6.5f).coerceIn(0f, 1f)
        vocalPulse += (vocalLift - vocalPulse) * if (vocalLift > vocalPulse) k(.90f) else k(.32f)
        bassPulse += (bassLift - bassPulse) * if (bassLift > bassPulse) k(.90f) else k(.32f)
        accent = Color.rgb(
            (Color.red(accent) + (Color.red(targetAccent) - Color.red(accent)) * k(.09f)).roundToInt(),
            (Color.green(accent) + (Color.green(targetAccent) - Color.green(accent)) * k(.09f)).roundToInt(),
            (Color.blue(accent) + (Color.blue(targetAccent) - Color.blue(accent)) * k(.09f)).roundToInt())
        secondary = Color.rgb(
            (Color.red(secondary) + (Color.red(targetSecondary) - Color.red(secondary)) * k(.09f)).roundToInt(),
            (Color.green(secondary) + (Color.green(targetSecondary) - Color.green(secondary)) * k(.09f)).roundToInt(),
            (Color.blue(secondary) + (Color.blue(targetSecondary) - Color.blue(secondary)) * k(.09f)).roundToInt())
        onWaveFrame?.invoke(envelope, time.toFloat(), accent, secondary, alpha, bassEnvelope, vocalPulse, bassPulse)
    }

    private companion object {
        /** Frame-rate tick: the wave moves at the display's 60 Hz like the glass around it. */
        const val TICK_MS = 16L
    }
}
