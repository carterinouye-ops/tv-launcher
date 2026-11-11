package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.KeyEvent
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.carter.glasslauncher.data.CatalogPage
import com.carter.glasslauncher.data.CatalogTitle
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.ui.StreamingBrowserController
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject

/** Deterministic card data, real views, focus, timers and Activity lifecycle on the TV. */
class PopularCarouselCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    private fun read(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)
    private fun write(owner: Any, name: String, value: Any?) = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(owner, value)
    private fun invoke(owner: Any, name: String) = owner.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(owner)
    private fun waitFor(message: String, timeout: Long = 8000L, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < end) {
            var ready = false
            runOnMainSync { ready = condition() }
            if (ready) return
            Thread.sleep(25)
        }
        error(message)
    }
    override fun onStart() {
        val report = JSONObject()
        try {
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(2000)
            val browser = read(activity, "streamingBrowser") as StreamingBrowserController
            val content = read(browser, "content") as RecyclerView
            val sections = read(browser, "sections")!!
            val popular = (1..3).map { CatalogTitle(it, "tv", "Popular check $it", "", null, null, "2026") }
            val originalPage = read(browser, "page")
            fun refresh(items: List<CatalogTitle> = popular) {
                (read(browser, "loadJob") as? Job)?.cancel()
                (read(browser, "selectionJob") as? Job)?.cancel()
                write(browser, "page", CatalogPage(items, popular.reversed(), popular.take(1), false))
                sections.javaClass.getDeclaredMethod("refresh", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(sections, true)
                @Suppress("UNCHECKED_CAST")
                (read(browser, "serviceButtons") as List<View>).first().requestFocus()
                (content.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0, 0)
            }
            fun hero() = read(browser, "attachedHero")!!
            fun selected() = read(hero(), "selected") as Int
            fun scheduled() = read(browser, "heroRotationScheduled") as Boolean
            fun sidebarFocus() {
                @Suppress("UNCHECKED_CAST")
                (read(browser, "serviceButtons") as List<View>).first().requestFocus()
            }
            fun moving() = read(hero(), "isMoving") as Boolean
            fun remote(direction: Int) {
                val action = read(hero(), "action") as View
                action.requestFocus()
                val key = if (direction < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                check(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))) { "Hero did not handle remote direction" }
                check(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))) { "Hero leaked remote key release" }
                check(action.isFocused) { "Remote navigation moved focus off the hero" }
            }
            fun assertWheel(items: List<CatalogTitle> = popular) {
                val wheel = hero()
                @Suppress("UNCHECKED_CAST")
                val cards = read(wheel, "cards") as List<Any>
                @Suppress("UNCHECKED_CAST")
                val pool = read(wheel, "allCards") as List<Any>
                check(pool.size == 4 && cards.size == 3) { "Wheel grew beyond its fixed card pool" }
                val center = read(cards[1], "frame") as View
                val frame = read(wheel, "frame") as View
                check(kotlin.math.abs(center.width * 9 - center.height * 16) < 16) { "Center photograph is not 16:9" }
                check(kotlin.math.abs(center.left + center.width / 2f - frame.width / 2f) < 1f && center.translationX == 0f) {
                    "Selected card is not centered"
                }
                val visible = android.graphics.Rect()
                check(frame.getGlobalVisibleRect(visible) && visible.width() == frame.width && visible.height() == frame.height) {
                    "Wheel does not fit the page viewport"
                }
                for (i in cards.indices) {
                    val expected = if (items.isEmpty() || (items.size == 1 && i != 1)) null
                        else items[Math.floorMod(selected() + i - 1, items.size)].key
                    check(read(cards[i], "boundKey") == expected) { "Wrong centre/neighbour title in slot $i" }
                    val card = read(cards[i], "frame") as View
                    if (i == 1) check(card.scaleX == 1f && card.alpha == 1f && card.rotationY == 0f)
                    else if (items.size > 1) {
                        check(card.scaleX in 0.83f..0.85f && card.alpha == 1f) { "Side cards are not smaller with full artwork before the edge fade" }
                        check(if (i == 0) card.rotationY in 31f..33f else card.rotationY in -33f..-31f) { "Side cards do not follow the wheel perspective" }
                        check(card.cameraDistance > card.width) { "Perspective camera is too close" }
                        check(if (i == 0) card.translationX < 0 else card.translationX > 0)
                    } else check(card.alpha == 0f) { "Empty neighbour remained visible" }
                }
                check(frame.isHorizontalFadingEdgeEnabled == (items.size > 1))
                if (items.size > 1) check(frame.horizontalFadingEdgeLength > frame.width * .12f)
                val spare = read(wheel, "spare")!!
                check(read(spare, "boundKey") == null && (read(spare, "frame") as View).alpha == 0f)
                report.put("center_card_width_px", center.width).put("center_card_height_px", center.height)
                    .put("full_wheel_visible", true).put("fixed_card_pool", pool.size)
                    .put("centered_with_smaller_curved_neighbours", true)
            }
            runOnMainSync { browser.open() }
            waitFor("Browser did not open") { (read(browser, "progress") as Float) >= .999f }
            Thread.sleep(500)
            runOnMainSync { refresh() }
            waitFor("Carousel did not start") { read(browser, "attachedHero") != null && scheduled() }
            runOnMainSync {
                @Suppress("UNCHECKED_CAST")
                val rows = read(sections, "rows") as List<Any>
                val headings = rows.map { read(it, "heading") as String }
                check(headings == listOf("Popular", "Continue Watching", "You may like")) { "Wrong rows: $headings" }
                check(read(hero(), "titles") == popular) { "Top cards do not use Popular" }
                report.put("rows", JSONArray(headings)).put("popular_is_top_carousel", true)
                assertWheel()
            }
            // Rebind once more to establish the exact start of a fresh interval.
            var began = 0L
            runOnMainSync { refresh(); began = SystemClock.elapsedRealtime() }
            waitFor("Rebound carousel did not start") { scheduled() }
            Thread.sleep(4100)
            runOnMainSync { check(selected() == 0) { "Advanced before 4.5 seconds" } }
            waitFor("Did not advance after 4.5 seconds", 2000) { selected() == 1 }
            val firstAdvance = SystemClock.elapsedRealtime() - began
            report.put("first_advance_ms", firstAdvance)
            check(firstAdvance in 4400..5800) { "Unexpected interval: $firstAdvance" }
            waitFor("First wheel move did not settle") { !moving() }
            runOnMainSync { assertWheel() }
            waitFor("Second card did not advance", 5000) { selected() == 2 }
            waitFor("Carousel did not wrap", 5000) { selected() == 0 }
            waitFor("Wrap did not settle") { !moving() }
            runOnMainSync { assertWheel() }
            report.put("automatic_wrap", true)

            runOnMainSync {
                remote(1)
                sidebarFocus()
                check(selected() == 1) { "Manual next failed" }
            }
            Thread.sleep(150)
            runOnMainSync {
                check(moving()) { "Wheel did not animate" }
                @Suppress("UNCHECKED_CAST")
                val center = (read(hero(), "cards") as List<Any>)[1]
                val face = read(center, "frame") as View
                check(face.scaleX > .84f && face.scaleX < 1f && face.translationX > 0f) { "Incoming card did not enlarge toward center" }
                check(face.rotationY < 0f && face.rotationY > -32f) { "Incoming card did not straighten toward center" }
                report.put("incoming_scale_during_motion", face.scaleX).put("incoming_x_during_motion", face.translationX)
                    .put("incoming_rotation_y_during_motion", face.rotationY)
            }
            Thread.sleep(3950)
            runOnMainSync { check(selected() == 1) { "Manual change did not reset interval" } }
            waitFor("Manual reset never resumed", 2000) { selected() == 2 }
            report.put("manual_resets_interval", true)
            waitFor("Manual advance did not settle") { !moving() }
            runOnMainSync { (read(hero(), "action") as View).requestFocus() }
            waitFor("Focused hero did not schedule rotation") { scheduled() }
            Thread.sleep(4100)
            runOnMainSync { check(selected() == 2) { "Focus did not start a full interval" } }
            waitFor("Focused hero never advanced", 2000) { selected() == 0 }
            waitFor("Focused advance did not settle") { !moving() }
            runOnMainSync { check((read(hero(), "action") as View).isFocused); remote(-1) }
            waitFor("Focused manual skip did not settle") { !moving() && selected() == 2 && scheduled() }
            Thread.sleep(4100)
            runOnMainSync { check(selected() == 2) { "Manual skip reused the old countdown" } }
            waitFor("Focused manual skip did not restart autoplay", 2000) { selected() == 0 }
            waitFor("Restarted autoplay did not settle") { !moving() }
            runOnMainSync { remote(-1) }
            waitFor("Remote fixture did not settle") { !moving() && selected() == 2 }
            report.put("focus_restarts_full_interval", true).put("focused_manual_skip_restarts_4500ms", true)

            // Exercise actual Activity key dispatch as well as the listener checks above.
            runOnMainSync { (read(hero(), "action") as View).requestFocus() }
            sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitFor("Remote next did not wrap") { !moving() && selected() == 0 }
            runOnMainSync { check((read(hero(), "action") as View).isFocused); assertWheel() }
            sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            waitFor("Remote previous did not wrap") { !moving() && selected() == 2 }
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitFor("Back did not return to services") {
                @Suppress("UNCHECKED_CAST")
                browser.isActive && (read(browser, "serviceButtons") as List<View>).any { it.isFocused }
            }
            runOnMainSync {
                val chrome = read(hero(), "chrome") as android.view.ViewGroup
                check(chrome.childCount == 1) { "On-screen hero arrows remain" }
            }
            report.put("remote_left_right_wrap_and_back_to_services", true).put("hero_arrows_removed", true)

            runOnMainSync { invoke(browser, "showCredits") }
            waitFor("Dialog did not stop timer") { !scheduled() }
            Thread.sleep(4700)
            runOnMainSync {
                check(selected() == 2) { "Card changed behind dialog" }
                (read(browser, "detailsDialog") as AlertDialog).dismiss()
            }
            waitFor("Dialog dismissal did not resume timer") { scheduled() }
            report.put("dialog_pauses_and_resumes", true)
            runOnMainSync { (content.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(2, 0) }
            waitFor("Scrolled-away card still schedules rotation") { !scheduled() }
            runOnMainSync { (content.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0, 0) }
            waitFor("Visible card did not resume") { scheduled() }
            report.put("scroll_pauses_and_resumes", true)

            // Repeated commands keep only one queued direction and leave the neighbours coherent.
            waitFor("Wheel still moving before rapid-input check") { !moving() }
            var beforeRapid = 0
            runOnMainSync {
                beforeRapid = selected()
                remote(1)
                repeat(8) { remote(1) }
                remote(-1)
            }
            waitFor("Rapid input left the wheel moving", 3000) { !moving() && selected() == beforeRapid }
            runOnMainSync { assertWheel() }
            report.put("rapid_input_bounded_and_coherent", true)
            val allPopular = (1..24).map { CatalogTitle(100 + it, "tv", "Wheel check $it", "", null, null, "2026") }
            runOnMainSync { refresh(allPopular) }
            waitFor("Full Popular feed did not bind") { (read(hero(), "titles") as List<*>).size == 24 && !moving() }
            runOnMainSync {
                assertWheel(allPopular)
                remote(-1)
            }
            waitFor("Reverse wrap did not settle") { !moving() && selected() == 23 }
            runOnMainSync { assertWheel(allPopular); remote(1) }
            waitFor("Forward wrap did not settle") { !moving() && selected() == 0 }
            runOnMainSync { assertWheel(allPopular); refresh(popular.take(2)) }
            waitFor("Two-title feed did not bind") { (read(hero(), "titles") as List<*>).size == 2 && !moving() }
            runOnMainSync { assertWheel(popular.take(2)); remote(-1) }
            waitFor("Two-title wrap did not settle") { !moving() && selected() == 1 }
            runOnMainSync {
                assertWheel(popular.take(2))
                remote(1)
                refresh(allPopular)
            }
            waitFor("Replacement page retained old motion") { (read(hero(), "titles") as List<*>).size == 24 && !moving() }
            runOnMainSync { check(selected() == 0); assertWheel(allPopular) }
            report.put("all_24_popular_titles_and_both_wrap_directions", true)
                .put("two_title_loop_and_mid_motion_replacement", true)
            // Compare actual compositor pixels with full artwork and bare wallpaper.
            val imageFile = java.io.File.createTempFile("wheel-fade-", ".png", targetContext.cacheDir)
            val white = android.graphics.Bitmap.createBitmap(1280, 720, android.graphics.Bitmap.Config.ARGB_8888)
            white.eraseColor(android.graphics.Color.WHITE)
            imageFile.outputStream().use { white.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            white.recycle()
            runOnMainSync { refresh(popular.map { it.copy(backdrop = imageFile.absolutePath) }) }
            waitFor("Fade fixture did not load") {
                @Suppress("UNCHECKED_CAST")
                (read(hero(), "cards") as List<Any>).all { (read(it, "image") as android.widget.ImageView).drawable != null }
            }
            var wheelFrame: View? = null
            var sampleY = 0
            val location = IntArray(2)
            fun faces(): List<View> {
                @Suppress("UNCHECKED_CAST")
                return (read(hero(), "cards") as List<Any>).map { read(it, "frame") as View }
            }
            runOnMainSync {
                (read(hero(), "action") as View).requestFocus()
                wheelFrame = read(hero(), "frame") as View
                wheelFrame!!.getLocationOnScreen(location)
                val center = faces()[1]
                sampleY = location[1] + center.top + (center.height * .34f).toInt()
            }
            fun screenshot(): android.graphics.Bitmap {
                Thread.sleep(160)
                val raw = checkNotNull(uiAutomation.takeScreenshot())
                val pixels = checkNotNull(raw.copy(android.graphics.Bitmap.Config.ARGB_8888, false))
                raw.recycle(); return pixels
            }
            val faded = screenshot()
            runOnMainSync { wheelFrame!!.isHorizontalFadingEdgeEnabled = false; wheelFrame!!.invalidate() }
            val solid = screenshot()
            runOnMainSync { faces().forEach { it.alpha = 0f } }
            val background = screenshot()
            fun opacityAt(localX: Int): Double {
                val x = location[0] + localX
                val f = faded.getPixel(x, sampleY); val s = solid.getPixel(x, sampleY); val b = background.getPixel(x, sampleY)
                var numerator = 0.0; var denominator = 0.0
                for (shift in listOf(16, 8, 0)) {
                    val baseline = (b ushr shift) and 255
                    val delta = ((s ushr shift) and 255) - baseline
                    numerator += (((f ushr shift) and 255) - baseline) * delta.toDouble()
                    denominator += delta.toDouble() * delta
                }
                check(denominator > 200) { "Fade sample has insufficient contrast" }
                return numerator / denominator
            }
            val width = wheelFrame!!.width
            val leftFade = listOf(.03f, .07f, .11f).map { opacityAt((width * it).toInt()) }
            val rightFade = listOf(.03f, .07f, .11f).map { opacityAt(width - 1 - (width * it).toInt()) }
            val x = location[0] + width / 2
            val f = faded.getPixel(x, sampleY); val s = solid.getPixel(x, sampleY)
            val centerDelta = listOf(16, 8, 0).maxOf { kotlin.math.abs(((f ushr it) and 255) - ((s ushr it) and 255)) }
            runOnMainSync {
                faces().forEach { it.alpha = 1f }
                wheelFrame!!.isHorizontalFadingEdgeEnabled = true; sidebarFocus()
            }
            faded.recycle(); solid.recycle(); background.recycle(); imageFile.delete()
            for (samples in listOf(leftFade, rightFade)) check(samples[0] < .4 && samples[2] > .7 &&
                samples[0] < samples[1] && samples[1] < samples[2]) { "Edge did not dissolve gradually: $samples" }
            check(centerDelta <= 1) { "Fade washed out the centered photograph" }
            report.put("pixel_verified_edge_dissolve", JSONObject()
                .put("left_outer_to_inner", JSONArray(leftFade)).put("right_outer_to_inner", JSONArray(rightFade))
                .put("center_max_channel_change", centerDelta))

            runOnMainSync { refresh(popular.take(1)) }
            Thread.sleep(300)
            runOnMainSync {
                check(!scheduled()) { "Single-card timer started" }; assertWheel(popular.take(1))
                remote(1); remote(-1); check(selected() == 0 && !moving())
                refresh(emptyList())
            }
            Thread.sleep(300)
            runOnMainSync {
                check(!scheduled()) { "Empty carousel timer started" }; assertWheel(emptyList())
                remote(1); remote(-1); check(!moving()); refresh()
            }
            waitFor("Fixture did not resume") { scheduled() }
            report.put("single_and_empty_do_not_schedule", true)
            var departingWheel: Any? = null
            runOnMainSync {
                departingWheel = hero()
                remote(1)
                check(moving())
            }
            targetContext.startActivity(Intent().setComponent(ComponentName("com.carter.glasslauncher.test",
                "com.carter.glasslauncher.check.ReturnProbeActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("Background timer survived") { !browser.isActive && !scheduled() }
            runOnMainSync { check(read(departingWheel!!, "isMoving") == false) { "Animation survived backgrounding" } }
            report.put("background_interrupt_settles_wheel", true)
            targetContext.startActivity(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("Launcher did not resume") { read(activity, "launcherActive") == true }
            runOnMainSync { check(!scheduled()); browser.open() }
            waitFor("Browser did not reopen") { (read(browser, "progress") as Float) >= .999f }
            runOnMainSync { refresh() }
            waitFor("Reopened timer did not start") { scheduled() }
            runOnMainSync { browser.close() }
            waitFor("Close left timer active") { !browser.isActive && !scheduled() }
            Thread.sleep(4700)
            runOnMainSync {
                check(!scheduled())
                write(browser, "page", originalPage)
            }
            report.put("background_return_and_close_clean", true).put("passed", true)
        } catch (error: Throwable) { report.put("passed", false).put("error", error.stackTraceToString()) }
        finish(if (report.optBoolean("passed")) 0 else 1, Bundle().apply { putString("report", report.toString()) })
    }
}
