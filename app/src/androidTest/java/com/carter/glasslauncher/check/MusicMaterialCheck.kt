package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Bundle
import android.util.Base64
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.gl.GlShader
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

/** Test the production wave shader on the TV driver, independently of UI focus. */
class MusicMaterialCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = JSONObject()
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var surface = EGL14.EGL_NO_SURFACE
        var context = EGL14.EGL_NO_CONTEXT
        var program = 0
        val buffers = IntArray(1)
        try {
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1))
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE), 0, configs, 0, 1, count, 0) && count[0] == 1)
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 512, EGL14.EGL_HEIGHT, 512, EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, surface, surface, context))
            val companion = GlassRenderer::class.java.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
            val fragment = companion.javaClass.getDeclaredMethod("waveFragment").apply { isAccessible = true }.invoke(companion) as String
            program = GlShader.buildProgram("""#version 300 es
                in vec2 aPosition;
                void main() { gl_Position = vec4(aPosition, 0.0, 1.0); }
            """.trimIndent(), fragment.replace("out vec4 fragColor;", "out vec4 fragColor;\nuniform int uTestLayer;")
                .replace("float i = float(layer);", "if (uTestLayer >= 0 && layer != uTestLayer) continue;\n        float i = float(layer);"))
            check(program != 0) { "Production wave shader failed to link" }
            GLES20.glUseProgram(program)
            GLES20.glViewport(0, 0, 512, 512)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glGenBuffers(1, buffers, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buffers[0])
            val vertices = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder()).asFloatBuffer()
            vertices.put(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f)).rewind()
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 24, vertices, GLES20.GL_STATIC_DRAW)
            val attribute = GLES20.glGetAttribLocation(program, "aPosition")
            GLES20.glEnableVertexAttribArray(attribute)
            GLES20.glVertexAttribPointer(attribute, 2, GLES20.GL_FLOAT, false, 0, 0)
            fun u(name: String) = GLES20.glGetUniformLocation(program, name)
            GLES20.glUniform2f(u("uScreen"), 512f, 512f)
            GLES20.glUniform1f(u("uWaveDiv"), 1f)
            GLES20.glUniform2f(u("uWaveOrigin"), 0f, 0f)
            val pixels = ByteBuffer.allocateDirect(512 * 512 * 4)
            val geometryRenderer = GlassRenderer()
            val waveRect = GlassRenderer::class.java.getDeclaredMethod("waveRect",
                com.carter.glasslauncher.gl.GlassPanel::class.java,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType).apply { isAccessible = true }
            val drawingPlayer = GlassRenderer::class.java.getDeclaredField("drawingPlayer").apply { isAccessible = true }
            val drawingWave = GlassRenderer::class.java.getDeclaredField("drawingWave").apply { isAccessible = true }
            val scratch = GlassRenderer::class.java.getDeclaredField("waveRectScratch").apply { isAccessible = true }
            val rectangles = JSONObject()
            fun render(compact: Boolean = false, time: Float = 4f, colorTime: Float = 4f,
                mid: Float = .45f, bass: Float = .4f, pulse: Float = .2f,
                cool: Boolean = false, amount: Float = 1f, highs: Float = 0f,
                vocalPulse: Float = pulse, bassPulse: Float = pulse, highPulse: Float = 0f,
                layer: Int = -1, rgbLayers: Boolean = false, motion: Float = 1f): ByteArray {
                GLES20.glUniform1f(u("uPlayerMaterial"), if (compact) 0f else 1f)
                drawingPlayer.set(geometryRenderer, com.carter.glasslauncher.gl.MusicPlayerFrame(
                    progress = if (compact) 0f else 1f, waveBottom = 348f))
                drawingWave.set(geometryRenderer, com.carter.glasslauncher.gl.MusicWaveFrame(
                    energy=mid, bass=bass, vocalPulse=pulse, bassPulse=pulse))
                val panel = if (compact) com.carter.glasslauncher.gl.GlassPanel(32f,210f,480f,302f)
                    else com.carter.glasslauncher.gl.GlassPanel(48f,60f,464f,450f)
                waveRect.invoke(geometryRenderer, panel, 1f, 1f)
                val rect = (scratch.get(geometryRenderer) as FloatArray).copyOf()
                rectangles.put(if(compact) "compact" else "expanded", org.json.JSONArray(rect.toList()))
                if (!compact && mid==0f && bass==0f && pulse==0f) rectangles.put("expanded_quiet", org.json.JSONArray(rect.toList()))
                if (!compact && pulse==1f) rectangles.put("expanded_thump", org.json.JSONArray(rect.toList()))
                GLES20.glUniform4f(u("uWaveRect"), rect[0], rect[1], rect[2], rect[3])
                GLES20.glUniform4f(u("uWave"), mid, time, amount, bass)
                GLES20.glUniform3f(u("uWavePulse"), vocalPulse, bassPulse, highPulse)
                GLES20.glUniform1f(u("uWaveHighs"), highs)
                GLES20.glUniform1f(u("uWaveMotion"), motion)
                GLES20.glUniform1i(u("uTestLayer"), layer)
                if (cool) {
                    GLES20.glUniform3f(u("uWaveColor"), .025f, .15f, .88f)
                    GLES20.glUniform3f(u("uWaveSecondary"), .025f, .72f, .80f)
                    GLES20.glUniform3f(u("uWaveTertiary"), .14f, .025f, .88f)
                } else {
                    GLES20.glUniform3f(u("uWaveColor"), .88f, .025f, .09f)
                    GLES20.glUniform3f(u("uWaveSecondary"), .96f, .34f, .025f)
                    GLES20.glUniform3f(u("uWaveTertiary"), .88f, .14f, .03f)
                }
                if (rgbLayers) {
                    GLES20.glUniform3f(u("uWaveColor"), .92f, .02f, .02f)
                    GLES20.glUniform3f(u("uWaveSecondary"), .02f, .92f, .02f)
                    GLES20.glUniform3f(u("uWaveTertiary"), .02f, .02f, .92f)
                }
                val anchors = FloatArray(16)
                for (i in 0..3) {
                    val at = i * 4; val phase = i * 1.73
                    anchors[at] = (.5 + .44 * kotlin.math.sin(colorTime * (.27 + i * .037) + phase)).toFloat()
                    anchors[at + 1] = (.5 + .43 * kotlin.math.cos(colorTime * (.21 + i * .029) + phase * 1.41)).toFloat()
                    anchors[at + 2] = when (i) { 0 -> 0f; 1 -> 1f; 2 -> .24f; else -> .78f }
                    anchors[at + 3] = .48f + i * .055f
                }
                GLES20.glUniform4fv(u("uWaveAnchors[0]"), 4, anchors, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
                GLES20.glFinish(); pixels.clear()
                GLES20.glReadPixels(0, 0, 512, 512, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "GL render/read error" }
                return ByteArray(pixels.capacity()).also { pixels.rewind(); pixels.get(it) }
            }
            fun difference(a: ByteArray, b: ByteArray, alphaOnly: Boolean = false): Int {
                var changed = 0
                for (i in a.indices step 4) {
                    val range = if (alphaOnly) 3..3 else 0..2
                    if (range.any { kotlin.math.abs((a[i + it].toInt() and 255) - (b[i + it].toInt() and 255)) > 2 }) changed++
                }
                return changed
            }
            val warm = render()
            val cool = render(cool = true)
            val colorBase = render(rgbLayers = true)
            val colorShift = render(colorTime = 12f, rgbLayers = true)
            val motion = render(time = 8f)
            val bass = render(mid = 0f, bass = .95f, pulse = 0f)
            val quiet = render(mid = 0f, bass = 0f, pulse = 0f)
            val mids = render(mid = .95f, bass = 0f, pulse = 0f)
            val compactQuiet = render(compact = true, cool = true, mid = 0f, bass = 0f, pulse = 0f)
            val compactLoud = render(compact = true, cool = true, mid = .95f, bass = .95f, pulse = .7f)
            val compact = render(compact = true, cool = true)
            val thump = render(mid=.9f,bass=.95f,pulse=1f,highs=.85f,highPulse=1f)
            fun verticalExtent(a:ByteArray):Pair<Int,Int>{
                var top=512;var bottom=-1
                for(y in 0..511)for(x in 0..511){val at=(y*512+x)*4
                    if((0..2).any{(a[at+it].toInt() and 255)>18}){top=minOf(top,511-y);bottom=maxOf(bottom,511-y)}
                }
                return top to bottom
            }
            val quietExtent=verticalExtent(quiet);val thumpExtent=verticalExtent(thump)
            val flat=render(mid=0f,bass=0f,pulse=0f,motion=0f)
            val flatExtent=verticalExtent(flat)
            check(flatExtent.second>=flatExtent.first && flatExtent.second-flatExtent.first<(quietExtent.second-quietExtent.first)*.8f){"Paused light did not flatten: $flatExtent"}
            result.put("paused_flat_light_visible",true).put("paused_flat_extent",org.json.JSONArray(listOf(flatExtent.first,flatExtent.second)))
            check(rectangles.getJSONArray("expanded_quiet").toString()==rectangles.getJSONArray("expanded_thump").toString()){"Bass moved the whole wave rectangle"}
            check(thumpExtent.first<quietExtent.first-15 && thumpExtent.second>quietExtent.second+15){"Wave did not grow both ways: $quietExtent -> $thumpExtent"}
            result.put("fixed_center_during_bass",true).put("quiet_vertical_extent",org.json.JSONArray(listOf(quietExtent.first,quietExtent.second)))
                .put("thump_vertical_extent",org.json.JSONArray(listOf(thumpExtent.first,thumpExtent.second)))
            val none = render(amount = 0f)
            check(none.all { it.toInt() == 0 }) { "Amount zero left light behind" }
            val colorChanges = difference(colorBase, colorShift)
            check(colorChanges > 300) { "Color pools did not move" }
            check(difference(colorBase, colorShift, true) == 0) { "Color-only motion changed ribbon geometry" }
            check(difference(warm, motion, true) > 1000) { "Ribbons did not flow" }
            check(difference(quiet, bass, true) > 1000) { "Bass did not deform the material" }
            check(difference(quiet, mids, true) > 1000) { "Midrange did not deform the material" }
            fun totals(a: ByteArray): LongArray {
                val total = LongArray(3)
                for (i in a.indices step 4) for (c in 0..2) total[c] = total[c] + (a[i + c].toInt() and 255).toLong()
                return total
            }
            val isolation = org.json.JSONArray()
            for (compactSize in listOf(false, true)) for (ribbon in 0..2) {
                val neutral = render(compact=compactSize, mid=0f, bass=0f, pulse=0f, layer=ribbon, rgbLayers=true)
                val totals = totals(neutral)
                check(totals[ribbon] > totals[(ribbon+1)%3]*2 && totals[ribbon] > totals[(ribbon+2)%3]*2) {
                    "Ribbon $ribbon lost its assigned artwork hue"
                }
                for (signal in 0..2) {
                    val active = render(compact=compactSize, mid=if(signal==1).95f else 0f,
                        bass=if(signal==0).95f else 0f, highs=if(signal==2).95f else 0f,
                        pulse=0f, vocalPulse=if(signal==1)1f else 0f, bassPulse=if(signal==0)1f else 0f,
                        highPulse=if(signal==2)1f else 0f, layer=ribbon, rgbLayers=true)
                    val changed = difference(neutral, active, true)
                    check(if(signal==ribbon) changed>300 else changed==0) {
                        "Ribbon $ribbon incorrectly followed band $signal: $changed pixels"
                    }
                    isolation.put(org.json.JSONObject().put("compact",compactSize).put("ribbon",ribbon)
                        .put("signal",signal).put("geometry_changed_pixels",changed))
                }
            }
            result.put("independent_ribbon_bands",isolation).put("three_ribbon_hues_preserved",true)
            // Exercise the real packed FFT with isolated tones at two common output rates.
            for (sampleRate in listOf(44100,48000)) for ((index,hz) in listOf(1 to 125,0 to 1000,2 to 8000)) {
                val fft=ByteArray(1024);val bin=(hz*fft.size.toFloat()/sampleRate).toInt()
                fft[bin*2]=96
                val levels=FloatArray(3)
                com.carter.glasslauncher.util.AudioBandLevels.measure(fft,sampleRate*1000,levels)
                check(levels[index]>.7f && levels.indices.filter{it!=index}.all{levels[it]==0f}) {
                    "FFT tone leaked between bands: $hz Hz -> ${levels.toList()}"
                }
            }
            val silence=FloatArray(3){1f}
            com.carter.glasslauncher.util.AudioBandLevels.measure(ByteArray(1024),48000000,silence)
            check(silence.all{it==0f})
            result.put("fft_three_band_isolation",true)
            val cover=Bitmap.createBitmap(96,96,Bitmap.Config.ARGB_8888)
            val paint=android.graphics.Paint();val canvas=android.graphics.Canvas(cover)
            for((i,color)in listOf(android.graphics.Color.RED,android.graphics.Color.GREEN,android.graphics.Color.BLUE).withIndex()){
                paint.color=color;canvas.drawRect(i*32f,0f,(i+1)*32f,96f,paint)
            }
            val artworkColors=com.carter.glasslauncher.util.MusicArtworkPalette.extract(cover)
            check(artworkColors.toSet().size==3)
            check(artworkColors.map{c->listOf(android.graphics.Color.red(c),android.graphics.Color.green(c),android.graphics.Color.blue(c)).withIndex().maxByOrNull{it.value}!!.index}.toSet().size==3){"Three-color cover did not retain three distinct hues"}
            cover.eraseColor(android.graphics.Color.rgb(40,90,190))
            check(com.carter.glasslauncher.util.MusicArtworkPalette.extract(cover).toSet().size==3)
            cover.recycle()
            result.put("three_artwork_colors",org.json.JSONArray(artworkColors.toList())).put("single_color_cover_shades",true)
            val wt = totals(warm); val ct = totals(cool)
            check(wt[0] > wt[2] * 2 && ct[2] > ct[0] * 2) { "Artwork hues washed out" }
            var compactHeight = 0
            for (y in 0..511) if ((32 until 480).any { x ->
                val at = (y * 512 + x) * 4
                maxOf(compact[at].toInt() and 255, compact[at + 1].toInt() and 255, compact[at + 2].toInt() and 255) > 20
            }) compactHeight++
            check(compactHeight > 30) { "Compact ribbons collapsed into a line: $compactHeight rows" }
            fun png(a: ByteArray): String {
                val colors = IntArray(512 * 512)
                for (y in 0..511) for (x in 0..511) {
                    val at = ((511 - y) * 512 + x) * 4
                    colors[y * 512 + x] = android.graphics.Color.rgb(a[at].toInt() and 255, a[at + 1].toInt() and 255, a[at + 2].toInt() and 255)
                }
                val bitmap = Bitmap.createBitmap(colors, 512, 512, Bitmap.Config.ARGB_8888)
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); bitmap.recycle()
                return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
            result.put("passed", true).put("independent_color_changed_pixels", colorChanges)
                .put("color_motion_preserves_geometry", true).put("bass_response", true)
                .put("midrange_response", true).put("palette_hues_preserved", true)
                .put("compact_lit_rows", compactHeight).put("zero_amount_clear", true)
                .put("warm_png", png(warm)).put("compact_png", png(compact))
                .put("quiet_compact_png", png(compactQuiet)).put("loud_compact_png", png(compactLoud))
                .put("quiet_expanded_png", png(quiet)).put("bass_expanded_png", png(bass))
                .put("mid_expanded_png", png(mids)).put("thump_expanded_png",png(thump)).put("wave_rectangles", rectangles)
        } catch (error: Throwable) {
            result.put("passed", false).put("error", error.stackTraceToString())
        } finally {
            if (program != 0) GLES20.glDeleteProgram(program)
            if (buffers[0] != 0) GLES20.glDeleteBuffers(1, buffers, 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            // Instrumentation shares the app process; don't terminate its EGL display.
        }
        finish(if (result.optBoolean("passed")) 0 else 1, Bundle().apply { putString("report", result.toString()) })
    }
}
