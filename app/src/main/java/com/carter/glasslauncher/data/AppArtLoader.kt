package com.carter.glasslauncher.data

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Drawable
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** An app's TV banner and its launcher icon, either of which may be absent. */
data class AppArt(val banner: Drawable?, val icon: Drawable?)

/**
 * Loads app banners/icons off the main thread and keeps them in a small in-memory cache.
 *
 * Each lookup reads another package's resources, which is slow enough that doing it for
 * every installed app during enumeration visibly delayed the whole app row. Tiles now ask
 * for artwork as they bind and fill it in when it arrives.
 */
object AppArtLoader {
    // Bound coordination storage independently of how many packages have been seen.
    private val loads = Array(16) { Mutex() }
    private val cacheState = Any()
    private var generation = 0L

    // App packages can ship multi-megabyte banners. Bound retained artwork by bytes,
    // rather than letting sixty-four arbitrary-size drawables define the RAM budget.
    private val cache = object : LruCache<String, AppArt>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: AppArt): Int {
            fun bytes(drawable: Drawable?): Long = when (drawable) {
                null -> 0L
                is android.graphics.drawable.BitmapDrawable -> drawable.bitmap.allocationByteCount.toLong()
                else -> drawable.intrinsicWidth.coerceAtLeast(1).toLong() *
                    drawable.intrinsicHeight.coerceAtLeast(1) * 4L
            }
            return (bytes(value.banner) + if (value.icon === value.banner) 0L else bytes(value.icon))
                .coerceIn(1L,Int.MAX_VALUE.toLong()).toInt()
        }
    }

    /** Dropping references is safe: visible ImageViews still own their shared artwork. */
    fun trimMemory() {
        val bytes = synchronized(cacheState) {
            generation++
            cache.size().also { cache.evictAll() }
        }
        android.util.Log.d("LauncherMemory", "Released $bytes bytes of cached app artwork references")
    }

    fun cached(id: String): AppArt? = cache.get(id)
    fun invalidate(id: String) { synchronized(cacheState) { generation++; cache.remove(id) } }

    suspend fun load(context: Context, app: AppInfo): AppArt = withContext(Dispatchers.IO) {
        loads[(app.id.hashCode() and Int.MAX_VALUE) % loads.size].withLock {
            cache.get(app.id)?.let { return@withLock it }
            val ticket = synchronized(cacheState) { generation }

            val pm = context.packageManager
            val component = app.activityName?.let { ComponentName(app.packageName, it) }

            val banner = runCatching {
                component?.let { pm.getActivityBanner(it) }
                    ?: pm.getApplicationBanner(app.packageName)
            }.getOrNull() ?: runCatching {
                pm.getApplicationInfo(app.packageName, 0).loadBanner(pm)
            }.getOrNull()

            val icon = runCatching {
                component?.let { pm.getActivityIcon(it) } ?: pm.getApplicationIcon(app.packageName)
            }.getOrNull()

            // Upload bitmaps to the GPU now, on this background thread. Otherwise the first
            // frame that shows a new dock page uploads them all at once on the render thread,
            // which stalled page flips for up to half a second.
            listOf(banner, icon).forEach { (it as? android.graphics.drawable.BitmapDrawable)?.bitmap?.prepareToDraw() }
            ensureActive()
            AppArt(banner, icon).also {
                // A package update or memory trim can happen while PackageManager is
                // decoding. Such a request may finish for its caller without refilling cache.
                synchronized(cacheState) { if (ticket == generation) cache.put(app.id, it) }
            }
        }
    }
}
