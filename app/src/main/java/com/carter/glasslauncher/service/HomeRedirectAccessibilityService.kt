package com.carter.glasslauncher.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.util.AccessibilityHealer

/**
 * Fire TV won't let a third-party app become the system default launcher, so instead we
 * watch for the Amazon home launcher coming to the foreground and immediately bring our
 * own launcher activity back on top. We also try to intercept KEYCODE_HOME directly in
 * case the system delivers raw key events to accessibility services.
 */
class HomeRedirectAccessibilityService : AccessibilityService() {
    private val labelHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val captureInputLabels = Runnable {
        runCatching {
            val root = rootInActiveWindow
            try { com.carter.glasslauncher.data.HdmiLabelSync.capture(this, root) }
            finally { root?.recycle() }
        }.onFailure { Log.w(TAG, "Inputs window changed during label capture", it) }
    }
    private var foregroundAttempt = 0
    private var foregroundCheckPending = false
    private var lastLaunchAt = -1L
    private var homeKeyConsumed = false
    private var pausedUntil = 0L
    private var observedOurWindow = -1
    private val checksReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                ACTION_CHECK_FOREGROUND -> scheduleForegroundCheck()
                ACTION_PAUSE_REDIRECT -> pausedUntil = intent.getLongExtra(KEY_PAUSED_UNTIL, 0L)
            }
        }
    }
    private var observedAmazonWindow = -1
    private val handoffObserver = HomeHandoffObserver(this) {
        launchOurHome("system Home handoff")
        scheduleForegroundCheck()
    }
    private val foregroundCheck = object : Runnable {
        override fun run() {
            foregroundCheckPending = false
            if (!getSystemService(PowerManager::class.java).isInteractive || isRedirectPaused()) return
            // A successful start is already queued on the same main thread. Querying
            // the outgoing app's tree here can block that resume for several seconds.
            val sinceLaunch = SystemClock.elapsedRealtime() - lastLaunchAt
            if (lastLaunchAt >= 0 && sinceLaunch < 750L) {
                foregroundCheckPending = true
                labelHandler.postDelayed(this, 750L - sinceLaunch)
                return
            }
            foregroundAttempt++
            var otherApp = false
            val isHome = runCatching {
                val currentWindows = windows
                try {
                    val active = currentWindows.firstOrNull { it.isActive }
                    val title = active?.title?.toString().orEmpty()
                    val homeTitle = title.equals("Home", ignoreCase = true) ||
                        HOME_ACTIVITY_HINTS.any { title.contains(it, ignoreCase = true) }
                    if (active == null) return@runCatching false
                    if (!homeTitle) {
                        otherApp = true
                        return@runCatching false
                    }
                    if (active.id == observedAmazonWindow) return@runCatching true
                    // Window metadata belongs to system_server and does not wait for
                    // a busy streaming app to answer a UI-tree request. Its title alone
                    // is not sufficient to identify the owner, so keep the fallback.
                } finally { currentWindows.forEach { it.recycle() } }
                val root = rootInActiveWindow ?: return@runCatching false
                try {
                    if (root.packageName?.toString() != AMAZON_HOME_PACKAGE) {
                        otherApp = true
                        false
                    } else {
                        fun has(id: String): Boolean {
                            val nodes = root.findAccessibilityNodeInfosByViewId("$AMAZON_HOME_PACKAGE:id/$id")
                            return try { nodes.any { it.isVisibleToUser } }
                            finally { nodes.forEach { it.recycle() } }
                        }
                        has("featured_item_rotator_view_compose") && has("nav_container")
                    }
                } finally { root.recycle() }
            }.getOrDefault(false)
            if (isHome) launchOurHome("confirmed Amazon Home window")
            // A streaming app or Settings must keep owning the foreground. Only retry
            // while the window is unavailable or Amazon is still building its Home.
            if (!otherApp && foregroundAttempt < 5) {
                foregroundCheckPending = true
                labelHandler.postDelayed(this, 100L * (1 shl (foregroundAttempt - 1)))
            }
        }
    }

    fun scheduleForegroundCheck() {
        if (foregroundCheckPending) return
        foregroundCheckPending = true
        foregroundAttempt = 0
        labelHandler.post(foregroundCheck)
    }


    override fun onCreate() {
        super.onCreate()
        // Same-UID processes can ask for a check; other apps cannot trigger this receiver.
        androidx.core.content.ContextCompat.registerReceiver(this, checksReceiver,
            android.content.IntentFilter(ACTION_CHECK_FOREGROUND).apply { addAction(ACTION_PAUSE_REDIRECT) },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        pausedUntil = runCatching {
            java.io.DataInputStream(pauseFile(this).openRead()).use { it.readLong() }
        }.getOrElse { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getLong(KEY_PAUSED_UNTIL, 0L) }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            // Window updates from streaming apps are irrelevant to Home/HDMI detection.
            packageNames = arrayOf(AMAZON_HOME_PACKAGE, packageName,
                com.carter.glasslauncher.data.HdmiLabelSync.INPUT_PACKAGE)
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            notificationTimeout = 0
        }
        handoffObserver.start()
        AccessibilityHealer.serviceConnected(this)
        labelHandler.postDelayed(captureInputLabels, 300)
        // A reconnect/wake can leave Home already visible with no new activity event.
        scheduleForegroundCheck()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString() ?: return
        if (packageName == this.packageName) {
            // Only the launcher Activity owns Home. Account/input Activities in this
            // package must still be able to return to it with the Home button.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val activity = event.className?.toString().orEmpty()
                if (activity == MainActivity::class.java.name && event.windowId >= 0)
                    observedOurWindow = event.windowId
                else if (activity.endsWith("Activity")) observedOurWindow = -1
            }
            return
        }
        if (packageName == com.carter.glasslauncher.data.HdmiLabelSync.INPUT_PACKAGE) {
            labelHandler.removeCallbacks(captureInputLabels)
            labelHandler.postDelayed(captureInputLabels, 180)
        }
        if (packageName != AMAZON_HOME_PACKAGE || isRedirectPaused()) return
        if (event.windowId >= 0) observedAmazonWindow = event.windowId
        // Fire OS also sends generic container/content events when an existing Home
        // task comes back. Confirm the actual Home window before redirecting those.
        val className = event.className?.toString().orEmpty()
        val looksLikeHomeScreen = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            HOME_ACTIVITY_HINTS.any { className.contains(it, ignoreCase = true) }
        if (looksLikeHomeScreen) launchOurHome("Amazon Home activity")
        scheduleForegroundCheck()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_HOME) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                homeKeyConsumed = launchOurHome("Home key")
                if (homeKeyConsumed) return true
            } else if (event.action == KeyEvent.ACTION_UP && homeKeyConsumed) {
                homeKeyConsumed = false
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onDestroy() {
        unregisterReceiver(checksReceiver)
        handoffObserver.stop()
        labelHandler.removeCallbacksAndMessages(null)
        foregroundCheckPending = false
        AccessibilityHealer.serviceDisconnected(this)
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        handoffObserver.stop()
        labelHandler.removeCallbacksAndMessages(null)
        foregroundCheckPending = false
        AccessibilityHealer.serviceDisconnected(this)
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        // No-op.
    }

    private fun isRedirectPaused(): Boolean = System.currentTimeMillis() < pausedUntil

    private fun launchOurHome(reason: String): Boolean {
        if (isRedirectPaused() || !getSystemService(PowerManager::class.java).isInteractive) return false
        // Activity flags in the renderer's process are neither shared nor reliable after
        // its death. Match our own observed window against system-owned active metadata.
        if (observedOurWindow >= 0 && runCatching {
                val current = windows
                try { current.any { it.isActive && it.id == observedOurWindow } }
                finally { current.forEach { it.recycle() } }
            }.getOrDefault(false)) return true
        val now = SystemClock.elapsedRealtime()
        if (lastLaunchAt >= 0 && now - lastLaunchAt < 750L) return true
        return try {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
            lastLaunchAt = now
            labelHandler.removeCallbacks(foregroundCheck)
            foregroundCheckPending = false
            Log.i(TAG, "Restored launcher: $reason")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to redirect home", e)
            false
        }
    }

    companion object {
        private const val TAG = "HomeRedirect"
        private const val ACTION_PAUSE_REDIRECT = "com.carter.glasslauncher.PAUSE_HOME_REDIRECT"
        private fun pauseFile(context: Context) = android.util.AtomicFile(
            java.io.File(context.filesDir, "home-redirect-pause"))
        const val ACTION_CHECK_FOREGROUND = "com.carter.glasslauncher.CHECK_HOME_FOREGROUND"
        const val AMAZON_HOME_PACKAGE = "com.amazon.tv.launcher"
        private const val PREFS_NAME = "home_redirect_prefs"
        private const val KEY_PAUSED_UNTIL = "paused_until"

        // Observed across Fire OS versions: "HomeActivity_vNext" (Fire OS 7/8) and plain
        // "HomeActivity" on older builds. Deliberately does NOT match "Settings", "Search",
        // etc. so those stay usable when reached via our pills.
        private val HOME_ACTIVITY_HINTS = listOf("HomeActivity", ".home.")

        /** Called by the hidden "Fire TV Home" tile before it launches the Amazon home. */
        fun pauseRedirectFor(context: Context, millis: Long) {
            val until = System.currentTimeMillis() + millis
            // A tiny atomic snapshot survives a helper restart; the private broadcast
            // updates an existing helper without rereading files on Home events.
            val file = pauseFile(context)
            var output: java.io.FileOutputStream? = null
            try {
                output = file.startWrite()
                java.io.DataOutputStream(output).writeLong(until)
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                Log.w(TAG, "Could not persist Home redirect pause", error)
            }
            context.sendBroadcast(Intent(ACTION_PAUSE_REDIRECT).setPackage(context.packageName)
                .putExtra(KEY_PAUSED_UNTIL, until))
        }
    }
}
