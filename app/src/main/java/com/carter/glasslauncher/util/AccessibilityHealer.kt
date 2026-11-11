package com.carter.glasslauncher.util

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.carter.glasslauncher.service.HomeRedirectAccessibilityService
import java.lang.ref.WeakReference

/**
 * Keeps our home-redirect accessibility service switched on.
 *
 * Fire OS clears `enabled_accessibility_services` out from under third-party services --
 * observed here with no reboot involved (the box had 17 days of uptime), which silently
 * killed the Home-button redirect and dropped the user back on Amazon's launcher.
 *
 * Re-enabling needs WRITE_SECURE_SETTINGS, which is granted once over adb:
 *   adb shell pm grant com.carter.glasslauncher android.permission.WRITE_SECURE_SETTINGS
 *
 * Without that permission every call here is a no-op that just logs, so the app still runs
 * fine -- it simply can't repair itself.
 */
object AccessibilityHealer {

    private const val TAG = "AccessibilityHealer"
    private const val MIN_REPAIR_INTERVAL_MS = 5_000L
    private const val RETRY_GRACE_MS = 250L
    private const val BINDING_GRACE_MS = 5_000L
    private const val WAKE_BINDING_GRACE_MS = 750L

    @Volatile
    private var lastRepairAt = -MIN_REPAIR_INTERVAL_MS

    private val handler = Handler(Looper.getMainLooper())

    private var retry: Runnable? = null
    private var retryAt = Long.MAX_VALUE
    private var connected: WeakReference<HomeRedirectAccessibilityService>? = null
    private var missingBindingSince = -1L
    private var wakeCheckUntil = 0L
    private var rebindPending = false
    private var serviceProcess = false
    private var failedRebinds = 0

    fun serviceConnected(service: HomeRedirectAccessibilityService) {
        serviceProcess = true
        connected = WeakReference(service)
        missingBindingSince = -1L
        retry?.let(handler::removeCallbacks)
        retry = null; retryAt = Long.MAX_VALUE
        Log.i(TAG, "Home helper connected")
    }

    fun serviceDisconnected(service: HomeRedirectAccessibilityService) {
        if (connected?.get() !== service) return
        connected = null
        missingBindingSince = SystemClock.elapsedRealtime()
        // The notification listener in the UI process owns repairs. Repairing from
        // both processes could re-enable the component before an unbind completes.
        Log.i(TAG, "Home helper disconnected; listener watchdog owns recovery")
    }

    /** Backup for a Home window update that Fire OS never delivered to our helper. */
    fun checkForeground(context: Context) {
        connected?.get()?.let { it.scheduleForegroundCheck(); return }
        context.sendBroadcast(android.content.Intent(HomeRedirectAccessibilityService.ACTION_CHECK_FOREGROUND)
            .setPackage(context.packageName))
    }

    /** Framework's enabled-service result contains the actually bound services. */
    fun isBound(context: Context): Boolean = runCatching {
        context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { info ->
                val service = info.resolveInfo?.serviceInfo
                service != null && ComponentName(service.packageName, service.name) ==
                    ComponentName(context, HomeRedirectAccessibilityService::class.java)
            }
    }.getOrDefault(false)

    fun onWake(context: Context) {
        wakeCheckUntil = SystemClock.elapsedRealtime() + BINDING_GRACE_MS
        ensureEnabled(context)
        checkForeground(context)
    }

    /**
     * A repair that gets rate-limited must not simply be dropped: the two halves of the
     * setting are often cleared back to back, and the second change would otherwise land
     * inside the cooldown and never be retried, leaving the service listed but switched
     * off. Re-check once the cooldown expires.
     */
    private fun scheduleRetry(context: Context, delayMs: Long) {
        val at = SystemClock.elapsedRealtime() + delayMs
        if (retry != null && retryAt <= at) return
        retry?.let(handler::removeCallbacks)
        val appContext = context.applicationContext
        retry = Runnable {
            retry = null; retryAt = Long.MAX_VALUE
            ensureEnabled(appContext)
        }.also { handler.postDelayed(it, delayMs) }
        retryAt = at
    }

    private fun ourService(context: Context): String =
        ComponentName(context, HomeRedirectAccessibilityService::class.java).flattenToString()

    /**
     * Healthy means both halves are set: our component is in the enabled-services list AND
     * the global accessibility master switch is on. Fire OS has been seen clearing either
     * one independently, and with the master switch off the service stays unbound even
     * though the list still names it.
     */
    fun isEnabled(context: Context): Boolean =
        isListed(context) && isMasterSwitchOn(context)

    private fun isListed(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { isOurs(context, it) }
    }

    private fun isOurs(context: Context, entry: String): Boolean =
        ComponentName.unflattenFromString(entry) ==
            ComponentName(context, HomeRedirectAccessibilityService::class.java)

    private fun isMasterSwitchOn(context: Context): Boolean = try {
        Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED) == 1
    } catch (e: Settings.SettingNotFoundException) {
        false
    }

    /**
     * Adds our service back to the enabled list if it's missing, preserving any other
     * services the user has on (VoiceView, screen magnifier, ...). Rate-limited so a
     * system component that insists on disabling us can't spin us into a tight loop.
     *
     * @return true if a repair was actually written.
     */
    fun ensureEnabled(context: Context): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { ensureEnabled(context.applicationContext) }
            return false
        }
        if (serviceProcess || rebindPending) return false

        val now = SystemClock.elapsedRealtime()
        val settingsHealthy = isEnabled(context)
        if (settingsHealthy && isBound(context)) {
            failedRebinds = 0; missingBindingSince = -1L
            retry?.let(handler::removeCallbacks); retry = null; retryAt = Long.MAX_VALUE
            return false
        }
        if (settingsHealthy) {
            if (missingBindingSince < 0) missingBindingSince = now
            val grace = if (now < wakeCheckUntil) WAKE_BINDING_GRACE_MS else BINDING_GRACE_MS
            val remaining = grace - (now - missingBindingSince)
            if (remaining > 0) {
                scheduleRetry(context, remaining + RETRY_GRACE_MS)
                return false
            }
        }

        val sinceLast = now - lastRepairAt
        val repairInterval = (MIN_REPAIR_INTERVAL_MS * (1L shl failedRebinds.coerceAtMost(4)))
            .coerceAtMost(60_000L)
        if (sinceLast < repairInterval) {
            scheduleRetry(context, repairInterval - sinceLast + RETRY_GRACE_MS)
            return false
        }
        lastRepairAt = now

        return try {
            val resolver = context.contentResolver
            if (settingsHealthy) {
                // Fire OS can mark a service crashed while leaving both settings on.
                // Remove only our component, then re-add it after unbind has completed.
                val current = Settings.Secure.getString(resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                val remaining = current.split(':').filter { it.isNotBlank() && !isOurs(context, it) }
                rebindPending = true
                failedRebinds++
                try {
                    check(Settings.Secure.putString(resolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, remaining.joinToString(":")))
                } catch (e: Exception) { rebindPending = false; throw e }
                val appContext = context.applicationContext
                handler.postDelayed({
                    rebindPending = false
                    missingBindingSince = SystemClock.elapsedRealtime()
                    // Restore directly; the repair cooldown must not leave us disabled.
                    restoreSettings(appContext)
                    scheduleRetry(appContext, BINDING_GRACE_MS + RETRY_GRACE_MS)
                }, 1_000L)
                Log.i(TAG, "Rebinding enabled but disconnected Home helper")
                return true
            }
            if (!restoreSettings(context)) return false
            missingBindingSince = now
            scheduleRetry(context, BINDING_GRACE_MS + RETRY_GRACE_MS)
            Log.i(TAG, "Re-enabled home-redirect accessibility service")
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot self-heal: WRITE_SECURE_SETTINGS not granted", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "Failed to re-enable accessibility service", e)
            false
        }
    }

    private fun restoreSettings(context: Context): Boolean = try {
        val resolver = context.contentResolver
        if (!isListed(context)) {
            val current = Settings.Secure.getString(resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val entries = current.split(':').filter { it.isNotBlank() }
            check(Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                (entries + ourService(context)).joinToString(":")))
        }
        if (!isMasterSwitchOn(context))
            check(Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1))
        true
    } catch (e: Exception) {
        Log.w(TAG, "Could not restore Home helper settings", e)
        false
    }
}
