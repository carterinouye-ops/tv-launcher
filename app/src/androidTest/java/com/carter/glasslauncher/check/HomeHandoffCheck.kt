package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.pm.PackageManager
import android.os.Bundle
import com.carter.glasslauncher.service.HomeHandoffObserver
import org.json.JSONObject

/** No privilege adoption: validates replay/sender filtering and the permission-denied path. */
class HomeHandoffCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject()
        try {
            val line = "1793900000.100 1000 1062 1153 I wm_set_resumed_activity: [0,com.amazon.tv.launcher/.ui.HomeActivity_vNext,bringingFoundTaskToFront]"
            val began = 1793900000000L; val now = began + 150
            fun valid(text: String, start: Long = began, at: Long = now) = HomeHandoffObserver.isCurrentHomeHandoff(text, start, at)
            check(valid(line))
            check(valid(line.replace("/.ui.HomeActivity_vNext", "/com.amazon.tv.launcher.ui.HomeActivity")))
            val rejected = listOf(line.replace(" 1000 ", " 10091 "), line.replace("[0,", "[10,"),
                line.replace("com.amazon.tv.launcher/", "com.example.other/"),
                line.replace("HomeActivity_vNext", "MainSettingsActivity"),
                line.replace("/.ui.HomeActivity_vNext", "/com.example.HomeActivity"),
                line.replace("HomeActivity_vNext", "HomeActivityFake"),
                line.replace("wm_set_resumed_activity", "some_other_event"), "malformed")
            rejected.forEach { check(!valid(it)) { "Accepted foreign event: $it" } }
            check(!valid(line, start = began + 101)) { "Replayed an event from before observer startup" }
            check(!valid(line, at = began + 851)) { "Accepted stale Home handoff" }
            check(!valid(line, at = began + 99)) { "Accepted future timestamp" }
            // READ_LOGS is deliberately not granted by this check.
            if (targetContext.checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) {
                val observer = HomeHandoffObserver(targetContext) { error("Permission-denied observer fired") }
                observer.start()
                val worker = HomeHandoffObserver::class.java.getDeclaredField("worker").apply { isAccessible = true }
                check(worker.get(observer) == null) { "Observer started without approved permission" }
                observer.stop()
                report.put("permission_denied_path", "no reader process or thread")
            }
            report.put("valid_cases", 2).put("rejected_cases", rejected.size + 3).put("passed", true)
        } catch (error: Throwable) { report.put("passed", false).put("error", error.stackTraceToString()) }
        finish(if (report.optBoolean("passed")) 0 else 1, Bundle().apply { putString("report", report.toString()) })
    }
}
