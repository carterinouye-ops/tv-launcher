package com.carter.glasslauncher.data

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.carter.glasslauncher.data.db.AppDatabase
import com.carter.glasslauncher.data.db.WatchHistoryEntity
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.lang.ref.WeakReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Bridges the Room-backed watch history table with artwork bitmaps saved to app-private
 * storage. De-dupes by package+title (the entity's primary key) and keeps the latest 20 per app, so music cannot displace television history.
 */
class WatchHistoryRepository(context: Context) {

    private val appContext = context.applicationContext
    private val database = AppDatabase.getInstance(appContext)
    private val dao = database.watchHistoryDao()
    private val artworkDir = File(appContext.filesDir, "artwork").apply { mkdirs() }

    suspend fun recordPlayback(
        packageName: String,
        title: String,
        subtitle: String?,
        artwork: Bitmap?,
        positionMs: Long,
        durationMs: Long,
        deepLinkUri: String?
    ): Unit = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext
        // Callbacks and polling can arrive together. Serialize persistence so artwork
        // replacement and the timing merge always see the latest successful update.
        writeLock.withLock {
            val id = idFor(packageName, title)
            val previous = dao.getById(id)
            val saved = artwork?.let { saveArtwork(id, it) }
            val entity = WatchHistoryEntity(
                id = id, packageName = packageName, title = title,
                subtitle = subtitle ?: previous?.subtitle,
                artworkPath = saved?.first ?: previous?.artworkPath ?: existingArtworkPath(id),
                positionMs = if (durationMs <= 0 && previous != null && previous.durationMs > 0) previous.positionMs else positionMs,
                durationMs = if (durationMs <= 0 && previous != null && previous.durationMs > 0) previous.durationMs else durationMs,
                lastUpdated = System.currentTimeMillis(),
                deepLinkUri = deepLinkUri ?: previous?.deepLinkUri
            )
            val unchanged = previous != null && entity.copy(lastUpdated = previous.lastUpdated) == previous
            if (unchanged && saved?.second != true && entity.lastUpdated - previous!!.lastUpdated < DUPLICATE_WINDOW_MS) {
                return@withLock
            }
            database.withTransaction {
                dao.upsert(entity)
                dao.trimForPackage(packageName, MAX_HISTORY)
            }
            Log.d(TAG, "persisted id=$id artworkWritten=${saved?.second == true}")
        }
    }

    /** Most recent thing played in one particular app, or null. */
    suspend fun latestFor(packageName: String): WatchHistoryEntity? =
        withContext(Dispatchers.IO) { dao.getLatestForPackage(packageName) }

    suspend fun getRecent(limit: Int = MAX_HISTORY): List<WatchHistoryEntity> =
        withContext(Dispatchers.IO) { dao.getRecent(limit) }

    suspend fun recentForPackages(packages: List<String>, limit: Int = 12): List<WatchHistoryEntity> =
        withContext(Dispatchers.IO) { dao.recentForPackages(packages, limit) }

    private fun existingArtworkPath(id: String): String? {
        val f = File(artworkDir, "$id.png")
        return if (f.exists()) f.absolutePath else null
    }

    /** Path plus whether pixels were rewritten; keep only weak references to compared art. */
    private fun saveArtwork(id: String, bitmap: Bitmap): Pair<String, Boolean>? {
        val file = File(artworkDir, "$id.png")
        val old = artworkStamps.get(file.absolutePath)
        val oldBitmap = old?.bitmap?.get()
        val unchanged = oldBitmap != null && !oldBitmap.isRecycled && !bitmap.isRecycled &&
            oldBitmap.generationId == old.generation &&
            (if (oldBitmap === bitmap) bitmap.generationId == old.generation else bitmap.sameAs(oldBitmap))
        if (unchanged && file.isFile && file.length() > 0) {
            artworkStamps.put(file.absolutePath, ArtworkStamp(WeakReference(bitmap), bitmap.generationId))
            return file.absolutePath to false
        }
        return try {
            val temporary = File(artworkDir, "$id.png.part")
            try {
                FileOutputStream(temporary).use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 90, out))
                }
                check(temporary.renameTo(file))
            } finally { temporary.delete() }
            artworkStamps.put(file.absolutePath, ArtworkStamp(WeakReference(bitmap), bitmap.generationId))
            file.absolutePath to true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save artwork for $id", e)
            null
        }
    }

    private fun idFor(packageName: String, title: String): String {
        val raw = "$packageName|$title"
        return try {
            val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray())
            digest.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            raw.hashCode().toString()
        }
    }

    companion object {
        private const val TAG = "WatchHistoryRepo"
        private const val DUPLICATE_WINDOW_MS = 30_000L
        private val writeLock = Mutex()
        private data class ArtworkStamp(val bitmap: WeakReference<Bitmap>, val generation: Int)
        private val artworkStamps = android.util.LruCache<String, ArtworkStamp>(32)
        const val MAX_HISTORY = 20
    }
}
