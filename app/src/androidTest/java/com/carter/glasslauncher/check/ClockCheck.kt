package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.Canvas
import android.widget.TextClock
import android.view.View
import androidx.core.content.res.ResourcesCompat
import com.carter.glasslauncher.R
import com.carter.glasslauncher.util.ClockNumerals
import java.nio.ByteBuffer
import java.io.File

class ClockCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = StringBuilder()
        try {
            val cache = ClockNumerals.Cache()
            var view: TextClock? = null
            fun layout(time: String): ClockNumerals.Layout {
                var result: ClockNumerals.Layout? = null
                runOnMainSync {
                    if (view == null) view = TextClock(targetContext).apply {
                        layoutParams = android.widget.FrameLayout.LayoutParams(1136,656)
                        typeface = ResourcesCompat.getFont(targetContext, R.font.inter_medium)
                        includeFontPadding = false; letterSpacing = -.02f; setTextColor(android.graphics.Color.WHITE)
                        setPadding(16,16,16,16)
                        gravity = android.view.Gravity.CENTER
                        setAutoSizeTextTypeUniformWithConfiguration(64,300,1,android.util.TypedValue.COMPLEX_UNIT_SP)
                    }
                    view!!.text = time
                    view!!.measure(View.MeasureSpec.makeMeasureSpec(1136,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(656,View.MeasureSpec.EXACTLY))
                    view!!.layout(0,0,1136,656)
                    result = ClockNumerals.layout(view!!)
                }
                return requireNotNull(result)
            }
            val profiles = mutableMapOf<String, ClockNumerals.Style>()
            for (hour in listOf(1,8,9,10,11,12,23)) for (minute in 0..59) {
                val l = layout("$hour:${minute.toString().padStart(2,'0')}")
                profiles[l.text.substringBefore(':')]?.let { check(it == l.style) { "Style moved at ${l.text}" } }
                profiles[l.text.substringBefore(':')] = l.style
                check(l.origins.last() + l.style.digitWidth <= 1120)
            }
            report.appendLine("PASS: fixed sizing, baseline and advances across 420 minute/hour layouts")
            fun bytes(b: ByteBuffer): ByteArray = ByteArray(b.capacity()).also { b.duplicate().apply { rewind() }.get(it) }
            val oldTimes = mutableListOf<Long>(); val newTimes = mutableListOf<Long>()
            for (time in listOf("8:08","8:09","8:10","8:11","8:18","8:19","8:59","9:00","9:59","10:00","11:59","12:00","4:46","7:47","23:59")) {
                val l = layout(time)
                if (time == "8:08") {
                    fun verticalCentre(index: Int): Float {
                        val b = l.bitmap(index); val p = IntArray(b.width*b.height)
                        b.getPixels(p,0,b.width,0,0,b.width,b.height)
                        var top = b.height; var bottom = 0
                        for (y in 0 until b.height) for (x in 0 until b.width) if (p[y*b.width+x] ushr 24 >= 128) {
                            top = minOf(top,y); bottom = maxOf(bottom,y)
                        }
                        b.recycle();return (top+bottom)*.5f
                    }
                    check(kotlin.math.abs(verticalCentre(0)-verticalCentre(1)) <= 3f) { "Original raised colon was lost" }
                }
                val source = Bitmap.createBitmap(1136,656,Bitmap.Config.ARGB_8888)
                val canvas = Canvas(source)
                for (i in time.indices) {
                    val part = l.bitmap(i)
                    canvas.drawBitmap(part,l.origins[i].toFloat(),0f,null);part.recycle()
                }
                var start = System.nanoTime()
                val reference = ReferenceClockDistanceField.create(source,l.groups)
                oldTimes += (System.nanoTime()-start)/1_000_000
                start = System.nanoTime()
                val actual = cache.create(l)
                newTimes += (System.nanoTime()-start)/1_000_000
                check(bytes(reference.distance.pixels).contentEquals(bytes(actual.distance.pixels))) { "Distance mismatch at $time" }
                check(bytes(reference.normals.pixels).contentEquals(bytes(actual.normals.pixels))) { "Normals mismatch at $time" }
                check(reference.anchors.contentEquals(actual.anchors)) { "Anchor mismatch at $time" }
                check(reference.inkBounds.contentEquals(actual.inkBounds)) { "Bounds mismatch at $time" }
                check(reference.strokeRadiusPx == actual.strokeRadiusPx) { "Stroke mismatch at $time" }
                if (time == "8:09" || time == "8:10" || time == "8:11") check(cache.generated <= if (time == "8:10") 2 else 1) { "Unexpected regenerated figures at $time: ${cache.generated}" }
                if (time in listOf("8:08","10:00")) {
                    File(targetContext.filesDir,"clock-${time.replace(':','-')}.png").outputStream().use { source.compress(Bitmap.CompressFormat.PNG,100,it) }
                    runOnMainSync {
                        val original = Bitmap.createBitmap(1136,656,Bitmap.Config.ARGB_8888)
                        view!!.draw(Canvas(original))
                        File(targetContext.filesDir,"original-${time.replace(':','-')}.png").outputStream().use { original.compress(Bitmap.CompressFormat.PNG,100,it) }
                        report.appendLine("Sizing $time original=${view!!.textSize}px fixed=${l.style.size}px features=${view!!.fontFeatureSettings} digit=${l.style.digitWidth}px")
                        original.recycle()
                    }
                }
                report.appendLine("PASS: $time matches every original distance/normal byte and morph metric; generated=${cache.generated}; old=${oldTimes.last()}ms new=${newTimes.last()}ms")
                android.util.Log.i("ClockCheck", report.lines().lastOrNull { it.isNotBlank() } ?: time)
                source.recycle()
            }
            report.appendLine("Reference times=$oldTimes; cached-composition times=$newTimes")
            finish(-1,Bundle().apply { putString("result",report.toString()) })
        } catch (e: Throwable) {
            finish(0,Bundle().apply { putString("result",report.toString()+"FAIL: "+android.util.Log.getStackTraceString(e)) })
        }
    }
}
