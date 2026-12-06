package com.carter.glasslauncher

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.carter.glasslauncher.util.AccessibilityHealer

class GlassLauncherApp : Application() {
    @Volatile var homeResumed = false
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_ON || intent?.action == Intent.ACTION_USER_PRESENT)
                AccessibilityHealer.onWake(applicationContext)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // These broadcasts require a runtime receiver. The notification listener keeps
        // this process available even when the launcher activity is behind another app.
        ContextCompat.registerReceiver(this, wakeReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            com.carter.glasslauncher.data.AppArtLoader.trimMemory()
    }

    companion object {
        lateinit var instance: GlassLauncherApp
            private set
    }
}
