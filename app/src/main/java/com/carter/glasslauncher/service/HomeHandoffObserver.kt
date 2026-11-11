package com.carter.glasslauncher.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper

/** Optional Fire OS path. Requires an explicitly approved, ADB-granted READ_LOGS permission. */
internal class HomeHandoffObserver(
    private val context: Context,
    private val onHomeHandoff: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var generation = 0
    @Volatile private var readerProcess: Process? = null
    private var worker: Thread? = null

    fun start() {
        if (running || context.checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) return
        running = true
        val token = ++generation
        fun active() = running && generation == token
        worker = Thread({
            var retryMs = 2_000L
            while (active() && context.checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED) {
                val startedAt = System.currentTimeMillis()
                var process: Process? = null
                try {
                    // Only activity handoff metadata. Never request general app/system logs,
                    // retain log lines, write them to disk, or transmit them anywhere.
                    val nextProcess = ProcessBuilder("logcat", "-b", "events", "-v", "epoch", "-v", "uid",
                        "-T", "1", "-s", "wm_set_resumed_activity:I", "*:S").start()
                    process = nextProcess
                    synchronized(this@HomeHandoffObserver) {
                        if (active()) readerProcess = nextProcess else nextProcess.destroy()
                    }
                    nextProcess.inputStream.bufferedReader().use { input ->
                        while (active()) {
                            val line = input.readLine() ?: break
                            val now = System.currentTimeMillis()
                            if (isCurrentHomeHandoff(line, startedAt, now)) {
                                main.post {
                                    // A stopped observer or delayed callback cannot steal a
                                    // later app's foreground. The service also honors pause/sleep.
                                    if (active() && isCurrentHomeHandoff(line, startedAt, System.currentTimeMillis()))
                                        onHomeHandoff()
                                }
                            }
                        }
                    }
                    nextProcess.destroy()
                } catch (_: Exception) {
                    // Accessibility remains the fallback if this optional path is unavailable.
                } finally {
                    process?.destroy()
                    synchronized(this@HomeHandoffObserver) {
                        if (readerProcess === process) readerProcess = null
                    }
                }
                if (!active()) break
                try { Thread.sleep(retryMs) } catch (_: InterruptedException) { break }
                retryMs = (retryMs * 2).coerceAtMost(30_000L)
            }
            if (generation == token) running = false
        }, "HomeHandoff").apply { isDaemon = true; start() }
    }

    fun stop() {
        val process = synchronized(this) {
            running = false
            generation++
            readerProcess.also { readerProcess = null }
        }
        main.removeCallbacksAndMessages(null)
        process?.destroy()
        worker?.interrupt()
        worker = null
    }

    companion object {
        // UID 1000 is system_server. A similarly named app log cannot trigger Home.
        private val record = Regex("^\\s*(\\d+)\\.(\\d+)\\s+1000\\s+\\d+\\s+\\d+\\s+I\\s+wm_set_resumed_activity:\\s*\\[0,([^,]+),[^]]+]\\s*$")

        fun isCurrentHomeHandoff(line: String, startedAt: Long, now: Long): Boolean {
            val match = record.matchEntire(line) ?: return false
            val seconds = match.groupValues[1].toLongOrNull() ?: return false
            if (seconds > Long.MAX_VALUE / 1000 - 1) return false
            val eventAt = seconds * 1000 + match.groupValues[2].take(3).padEnd(3, '0').toLong()
            if (eventAt < startedAt || now - eventAt !in 0L..750L) return false
            val component = match.groupValues[3]
            if (component.substringBefore('/') != HomeRedirectAccessibilityService.AMAZON_HOME_PACKAGE) return false
            val activity = component.substringAfter('/', "")
            if (!activity.startsWith('.') && !activity.startsWith(HomeRedirectAccessibilityService.AMAZON_HOME_PACKAGE + ".")) return false
            val name = activity.substringAfterLast('.')
            return name == "HomeActivity" || name == "HomeActivity_vNext"
        }
    }
}
