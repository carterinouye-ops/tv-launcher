package com.carter.glasslauncher.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/** Distinguishes a revoked/one-time grant from a permission the user declined. */
class MusicAudioAccess(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("music-visualizer", Context.MODE_PRIVATE)

    fun shouldRequest(): Boolean {
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onResult(true)
            return false
        }
        // The old "audio-access-requested" flag permanently blocked recovery, including
        // after one-time grants expired. Migrate it by allowing one fresh request.
        return !prefs.getBoolean(DENIED, false) || prefs.getBoolean(HAD_GRANT, false)
    }

    fun onResult(granted: Boolean) {
        if (prefs.getBoolean(HAD_GRANT, false) == granted &&
            prefs.getBoolean(DENIED, false) == !granted) return
        prefs.edit().putBoolean(HAD_GRANT, granted).putBoolean(DENIED, !granted).apply()
    }

    companion object {
        private const val HAD_GRANT = "audio-had-grant-v2"
        private const val DENIED = "audio-denied-v2"
    }
}
