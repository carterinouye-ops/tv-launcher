package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import com.carter.glasslauncher.data.AppArt
import com.carter.glasslauncher.data.AppArtLoader
import com.carter.glasslauncher.data.AppInfo
import com.carter.glasslauncher.data.TmdbArtworkRepository
import com.carter.glasslauncher.util.toBitmapOrNull
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Concurrent resource/file operations using real device resources and a local fake transport. */
class ArtworkEfficiencyCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val report = JSONObject(); var passed = true
        fun checkCase(name: String, block: (JSONObject) -> Unit) {
            val result = JSONObject()
            try { block(result); result.put("passed", true) }
            catch (error: Throwable) { passed = false; result.put("passed", false).put("error", error.toString()) }
            report.put(name, result)
        }
        checkCase("parallel_app_art") { result ->
            val app = AppInfo("__artwork_efficiency_check__", targetContext.packageName, null, "Test", null)
            AppArtLoader.invalidate(app.id)
            val results = runBlocking {
                val start = CompletableDeferred<Unit>()
                val jobs = List(32) { async(Dispatchers.IO) { start.await(); AppArtLoader.load(targetContext, app) } }
                start.complete(Unit); jobs.awaitAll()
            }
            val unique = Collections.newSetFromMap(IdentityHashMap<AppArt, Boolean>()).apply { addAll(results) }
            result.put("requests", results.size).put("unique_artwork_results", unique.size)
            check(unique.size == 1) { "Same app was loaded independently ${unique.size} times" }
            AppArtLoader.invalidate(app.id)
            val refreshed = runBlocking { AppArtLoader.load(targetContext, app) }
            check(refreshed !== results.first()) { "Invalidated artwork was reused" }
            AppArtLoader.invalidate(app.id)
        }
        checkCase("drawable_snapshot") { result ->
            val drawable = GradientDrawable().apply { setSize(400, 100); setColor(Color.BLUE); bounds = Rect(10, 20, 410, 120) }
            val original = Rect(drawable.bounds)
            val bitmap = checkNotNull(drawable.toBitmapOrNull(128))
            result.put("width", bitmap.width).put("height", bitmap.height).put("original_bounds_preserved", drawable.bounds == original)
            check(drawable.bounds == original) { "Color analysis changed shared drawable bounds" }
            check(bitmap.width == 128 && bitmap.height == 32) { "Snapshot distorted aspect ratio" }
            bitmap.recycle()
        }
        checkCase("atomic_artwork_downloads") { result ->
            val joined = CountDownLatch(2)
            URL.setURLStreamHandlerFactory { protocol ->
                if (protocol != "artworkaudit") null else object : URLStreamHandler() {
                    override fun openConnection(url: URL): URLConnection = object : HttpURLConnection(url) {
                        override fun connect() = Unit
                        override fun disconnect() = Unit
                        override fun usingProxy() = false
                        override fun getResponseCode() = 200
                        override fun getInputStream(): InputStream {
                            joined.countDown(); check(joined.await(4, TimeUnit.SECONDS))
                            val value = if (url.host == "first") 65 else 66
                            val delay = if (url.host == "first") 1L else 3L
                            return object : InputStream() {
                                var remaining = 262_144
                                override fun read(): Int = if (remaining-- > 0) value else -1
                                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                                    if (remaining <= 0) return -1
                                    Thread.sleep(delay)
                                    val count = minOf(length, remaining, 2048)
                                    java.util.Arrays.fill(buffer, offset, offset + count, value.toByte())
                                    remaining -= count
                                    return count
                                }
                            }
                        }
                    }
                }
            }
            val folder = File(targetContext.cacheDir, "artwork-efficiency-check").apply { mkdirs() }
            val target = File(folder, "cover.img").apply { writeText("previous complete cover") }
            val repository = TmdbArtworkRepository(targetContext)
            val download = TmdbArtworkRepository::class.java.getDeclaredMethod("download", String::class.java, File::class.java)
                .apply { isAccessible = true }
            val pool = Executors.newFixedThreadPool(2)
            try {
                val tasks = listOf("first", "second").map { host -> pool.submit<File?> {
                    download.invoke(repository, "artworkaudit://$host/cover", target) as? File
                } }
                val completed = tasks.map { it.get(8, TimeUnit.SECONDS) }
                val data = target.readBytes()
                result.put("successful_requests", completed.count { it != null }).put("final_bytes", data.size)
                check(completed.all { it != null }) { "Concurrent downloads collided on shared temporary storage" }
                check(data.size == 262_144 && (data.all { it == 65.toByte() } || data.all { it == 66.toByte() })) { "Partial or mixed artwork was published" }
                check(folder.listFiles()?.all { it == target } == true) { "Temporary artwork was left behind" }
            } finally { pool.shutdownNow(); folder.deleteRecursively() }
        }
        report.put("passed", passed)
        finish(if (passed) 0 else 1, Bundle().apply { putString("report", report.toString()) })
    }
}
