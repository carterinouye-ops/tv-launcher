package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import com.carter.glasslauncher.R
import com.carter.glasslauncher.ui.FocusScaleHelper
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.ui.RowMetrics
import com.carter.glasslauncher.ui.view.PagedDockView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Real attached RecyclerView, remote events and interrupted scrolls; no saved app order changes. */
class DockPagingCheck : Instrumentation() {
    private var nativeOnly = false
    override fun onCreate(arguments: Bundle?) { nativeOnly = arguments?.getString("phase") == "native"; super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject(); val cases = JSONArray(); val errors = JSONArray()
        var activity: MainActivity? = null; var overlay: FrameLayout? = null; var original: View? = null
        try {
            val host = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = host; Thread.sleep(1800)
            lateinit var stage: FrameLayout; lateinit var row: PagedDockView; lateinit var apps: Tiles
            lateinit var navigation: View
            val margin = host.resources.getDimensionPixelSize(R.dimen.screen_side_margin)
            val padding = host.resources.getDimensionPixelSize(R.dimen.dock_padding)
            val width = host.resources.displayMetrics.widthPixels - margin * 2
            val height = host.resources.getDimensionPixelSize(R.dimen.dock_height)
            val stride = RowMetrics.itemWidth(host) + RowMetrics.gap(host)
            val viewport = width - padding * 2
            val captureDirectory = host.externalMediaDirs.firstOrNull() ?: host.getExternalFilesDir(null)
            runOnMainSync {
                original = host.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                original?.visibility = View.INVISIBLE
                stage = FrameLayout(host).apply { setBackgroundColor(Color.BLACK) }
                overlay = stage
                host.addContentView(stage, ViewGroup.LayoutParams(-1, -1))
            }
            fun reset(count: Int) {
                runOnMainSync {
                    stage.removeAllViews()
                    navigation = View(host).apply { isFocusable = true }
                    stage.addView(navigation, FrameLayout.LayoutParams(400, 100).apply { leftMargin = 700; topMargin = 100 })
                    row = PagedDockView(host).apply {
                        clipChildren = false; clipToPadding = false
                        setPadding(padding, 0, padding, 0)
                    }
                    apps = Tiles(count, stride, RowMetrics.itemWidth(host), RowMetrics.tileHeight(host))
                    row.adapter = apps
                    stage.addView(row, FrameLayout.LayoutParams(width, height).apply { leftMargin = margin; topMargin = 700 })
                }
                Thread.sleep(180)
                runOnMainSync { check(row.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() == true) }
                Thread.sleep(220)
            }
            fun focus(position: Int) = runOnMainSync {
                check(row.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus() == true) { "Cannot focus $position" }
            }
            fun key(code: Int) {
                // Use the real input path: ordinary within-page focus navigation is
                // performed by ViewRoot after an unconsumed directional key.
                sendKeyDownUpSync(code)
                waitForIdleSync()
            }
            fun offset(): Int {
                val first = row.getChildAt(0) ?: return 0
                return row.getChildAdapterPosition(first) * stride - (first.left - row.paddingLeft)
            }
            fun snapshot(name: String, expectedOffset: Int? = null, expectedFocus: Int? = null) {
                Thread.sleep(300)
                runOnMainSync {
                    val position = row.focusedAdapterPosition()
                    val actual = offset()
                    val max = (apps.itemCount * stride - viewport).coerceAtLeast(0)
                    val focus = row.findFocus(); val bounds = Rect()
                    if (focus != null && focus !== row) { focus.getDrawingRect(bounds); row.offsetDescendantRectToMyCoords(focus, bounds) }
                    val aligned = actual == max || actual % (stride * row.itemsPerPage) == 0
                    val visible = apps.itemCount == 0 || (position in 0 until apps.itemCount && bounds.centerX() in row.paddingLeft until row.width - row.paddingRight)
                    val okay = aligned && visible && row.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                        (expectedOffset == null || abs(actual - expectedOffset) <= 1) && (expectedFocus == null || position == expectedFocus)
                    val item = JSONObject().put("name", name).put("passed", okay).put("offset", actual).put("focus", position)
                        .put("aligned", aligned).put("focus_visible", visible).put("focus_bounds", bounds.toShortString()).put("scroll_state", row.scrollState)
                    if (expectedOffset != null) item.put("expected_offset", expectedOffset)
                    if (expectedFocus != null) item.put("expected_focus", expectedFocus)
                    cases.put(item); if (!okay) errors.put(name)
                }
            }
            val right = KeyEvent.KEYCODE_DPAD_RIGHT; val left = KeyEvent.KEYCODE_DPAD_LEFT
            if (!nativeOnly) {
            reset(13); focus(4); key(right); Thread.sleep(55); key(right)
            snapshot("Interrupt forward page", viewport, 6)
            reset(13); focus(4); key(right); Thread.sleep(55); key(left)
            snapshot("Reverse during page", 0, 4)
            reset(13); focus(4); key(right); Thread.sleep(300); focus(9); key(right); Thread.sleep(300)
            repeat(3) { key(left); Thread.sleep(240) }
            snapshot("Return from partial final page", viewport, 7)
            reset(18)
            repeat(24) { key(right); Thread.sleep(25) }
            snapshot("Held right reaches final app", (18 * stride - viewport).coerceAtLeast(0), 17)
            repeat(24) { key(left); Thread.sleep(25) }
            snapshot("Held left returns to first app", 0, 0)
            reset(13); focus(4); key(right); Thread.sleep(50)
            runOnMainSync { row.stopScroll(); row.snapToPage() }
            snapshot("Pause during page", viewport, 5)
            reset(13); focus(4); key(right); Thread.sleep(300); focus(9); key(right); Thread.sleep(300)
            runOnMainSync { apps.count = 3; apps.notifyDataSetChanged() }
            snapshot("App list shrinks on final page", 0)
            runOnMainSync { apps.count = 13; apps.notifyDataSetChanged() }; Thread.sleep(200)
            snapshot("App list grows after shrink", 0)
            reset(13); focus(4); key(right); Thread.sleep(55)
            runOnMainSync { navigation.requestFocus() }
            Thread.sleep(350)
            runOnMainSync {
                val okay = navigation.isFocused && !row.hasFocus()
                cases.put(JSONObject().put("name", "Leaving dock during page keeps navigation focus").put("passed", okay))
                if (!okay) errors.put("Leaving dock during page keeps navigation focus")
            }
            focus(8); key(left)
            snapshot("Returning to dock ignores stale page focus", viewport, 7)
            reset(13); focus(4)
            lateinit var held: View
            runOnMainSync {
                held = row.findViewHolderForAdapterPosition(4)!!.itemView
                row.rearranging = true
                apps.notifyItemMoved(4, 5)
                row.carryHeldTileTo(5, held)
            }
            snapshot("Carry app across page boundary", viewport, 5)
            runOnMainSync { apps.notifyItemMoved(5, 4); row.carryHeldTileTo(4, held) }
            snapshot("Carry app back across page boundary", 0, 4)
            runOnMainSync { row.rearranging = false }
            }
            reset(13); focus(4); Thread.sleep(230)
            runOnMainSync { row.scrollBy(viewport - 2, 0) }
            fun countSliver(bitmap: Bitmap, xOffset: Int, yOffset: Int): Int {
                var count = 0
                for (y in yOffset until yOffset + height) for (x in xOffset + padding until xOffset + padding + 18) {
                    val color = bitmap.getPixel(x,y)
                    if (Color.red(color) < 20 && Color.green(color) > 200 && Color.blue(color) > 200) count++
                }
                return count
            }
            runOnMainSync {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                row.draw(Canvas(bitmap))
                val sliver = countSliver(bitmap, 0, 0); bitmap.recycle()
                cases.put(JSONObject().put("name", "Departed enlarged app leaves no edge sliver").put("passed", sliver == 0).put("sliver_pixels", sliver))
                if (sliver != 0) errors.put("Departed enlarged app leaves no edge sliver")
            }
            val nativeFrame = uiAutomation.takeScreenshot()
            check(nativeFrame != null) { "Native dock capture unavailable" }
            File(captureDirectory, "dock-native-edge.png").outputStream().use { nativeFrame.compress(Bitmap.CompressFormat.PNG,100,it) }
            val nativeSliver = countSliver(nativeFrame, margin, 700); nativeFrame.recycle()
            cases.put(JSONObject().put("name", "Native compositor leaves no departed-app sliver").put("passed", nativeSliver == 0).put("sliver_pixels", nativeSliver))
            if (nativeSliver != 0) errors.put("Native compositor leaves no departed-app sliver")
            // Inspect actual child drawing with a scroll offset but no platform fade layer.
            // This catches body pixels escaping into the outer dock edge on interruption.
            reset(13); focus(4)
            runOnMainSync {
                row.scrollBy(stride / 2, 0)
                val pad = 100; val bitmap = Bitmap.createBitmap(width + pad * 2, height + pad * 2, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap); canvas.translate(pad.toFloat(), pad.toFloat()); row.draw(canvas)
                var outside = 0
                for (y in pad until pad + height) for (x in 0 until bitmap.width) {
                    if ((x < pad || x >= pad + width) && Color.alpha(bitmap.getPixel(x,y)) != 0) outside++
                }
                File(captureDirectory,"dock-paging-clipping.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
                val okay = outside == 0
                cases.put(JSONObject().put("name","Moving tile body stays inside dock").put("passed",okay).put("outside_pixels",outside))
                if (!okay) errors.put("Moving tile body stays inside dock")
                row.snapToPage()
            }
            report.put("passed", errors.length() == 0)
        } catch (error: Throwable) { report.put("passed", false).put("error", error.stackTraceToString()) }
        finally {
            runOnMainSync { overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }; original?.visibility = View.VISIBLE }
        }
        report.put("cases",cases).put("failures",errors)
        finish(if (report.optBoolean("passed")) 0 else 1, Bundle().apply { putString("report",report.toString()) })
    }

    private class Tiles(var count: Int, val stride: Int, val faceWidth: Int, val faceHeight: Int) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = count
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val item = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(stride, -1); clipChildren = false; clipToPadding = false
            }
            val face = View(parent.context).apply { id = R.id.tile_root; isFocusable = true; setBackgroundColor(Color.CYAN); FocusScaleHelper.attach(this) }
            item.addView(face, FrameLayout.LayoutParams(faceWidth, faceHeight, android.view.Gravity.CENTER))
            return object : RecyclerView.ViewHolder(item) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val face = (holder.itemView as ViewGroup).getChildAt(0)
            face.contentDescription = "Dock test $position"; FocusScaleHelper.resetVisuals(face)
        }
    }
}
