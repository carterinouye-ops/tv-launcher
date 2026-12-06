package com.carter.glasslauncher.data

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import com.carter.glasslauncher.BuildConfig
import com.carter.glasslauncher.data.db.WatchHistoryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.atomic.AtomicBoolean

/** Metadata only: artwork is loaded separately, at visible-card size. */
data class CatalogTitle(
    val id: Int, val type: String, val title: String, val overview: String,
    val poster: String?, val backdrop: String?, val year: String,
    val genres: List<Int> = emptyList(), val history: WatchHistoryEntity? = null
) {
    val key: String get() = history?.id ?: "$type:$id"
}
data class CatalogPage(val popular: List<CatalogTitle>, val discoveries: List<CatalogTitle>,
    val continuing: List<CatalogTitle>, val personalized: Boolean, val offline: Boolean = false)

/** Small, disk-cached provider discovery feeds; no account credentials or local AI model. */
class StreamingCatalogRepository(context: Context) {
    private val cache = File(context.cacheDir, "streaming-catalog").apply { mkdirs() }
    private val history = WatchHistoryRepository(context)
    private val artwork = TmdbArtworkRepository(context)
    val region: String = Locale.getDefault().country.takeIf { it.length == 2 } ?: "US"
    val configured: Boolean get() = BuildConfig.TMDB_API_KEY.isNotBlank()
    private class LoadState:AbstractCoroutineContextElement(Key){
        companion object Key:CoroutineContext.Key<LoadState>
        val stale=AtomicBoolean(false)
    }
    private data class ParsedPage(val history:List<WatchHistoryEntity>,val at:Long,val page:CatalogPage)
    private val pages=LruCache<String,ParsedPage>(6)
    private fun pageKey(services:List<StreamingService>)=region+":"+services.map{it.provider}.distinct().sorted().joinToString(",")
    /** A fast display snapshot; load() still checks current local watch history on IO. */
    fun cachedPage(services:List<StreamingService>):CatalogPage?=pages.get(pageKey(services))
        ?.takeIf{SystemClock.elapsedRealtime()-it.at<120_000L}?.page

    suspend fun load(services: List<StreamingService>): CatalogPage = withContext(Dispatchers.IO+LoadState()) {
        val records = history.recentForPackages(services.map { it.app.packageName }, 12)
            .filter { it.title.isNotBlank() && (it.durationMs <= 0L ||
                (it.positionMs > 30_000 && it.positionMs < it.durationMs * .95)) }
        val key=pageKey(services)
        pages.get(key)?.takeIf{it.history==records && SystemClock.elapsedRealtime()-it.at<120_000L}
            ?.let{return@withContext it.page}
        val continuing = records.map { record ->
            val path = cachedArtwork(record)
            CatalogTitle(0, "tv", record.title, record.subtitle.orEmpty(), path, path, "", history = record)
        }
        if (!configured || services.isEmpty()) return@withContext CatalogPage(emptyList(), emptyList(), continuing, false)
        val providers = services.map { it.provider }.distinct().joinToString("|")
        val query = "watch_region=$region&with_watch_providers=${encode(providers)}&with_watch_monetization_types=flatrate&include_adult=false&language=en-US"
        // The top carousel uses these same provider-filtered Popular feeds.
        // There is no separate Featured feed to fetch or enrich.
        val feeds = coroutineScope {
            listOf(
                async { discover("tv", query) },
                async { discover("movie", query) }
            ).awaitAll()
        }
        val tv=feeds[0];val movies=feeds[1]
        val popular = interleave(tv, movies).distinctBy { it.key }.take(24)
        // Three small title searches at most, cached alongside discovery feeds. Prefer real TV watch history.
        val interests = records.take(3).flatMap { record ->
            val q = "search/tv?query=${encode(ShowCandidate(record.title, record.subtitle).names().lastOrNull() ?: record.title)}&include_adult=false"
            val first = json(q)?.optJSONArray("results")?.optJSONObject(0)
            first?.optJSONArray("genre_ids")?.let { a -> (0 until a.length()).map { a.optInt(it) } }.orEmpty()
        }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(2).map { it.key }
        val discoveries = if (interests.isNotEmpty()) {
            discover("tv", "$query&with_genres=${encode(interests.joinToString("|"))}&vote_count.gte=40")
                .filterNot { item -> records.any { it.title.equals(item.title, true) } }.take(18)
        } else movies.drop(6).plus(tv.drop(6)).distinctBy { it.key }.take(18)
        val loaded=CatalogPage(popular, discoveries, continuing,
            interests.isNotEmpty(), coroutineContext[LoadState]?.stale?.get()==true)
        coroutineContext.ensureActive()
        // Failed/empty responses must remain retryable; cache only usable pages.
        if(loaded.popular.isNotEmpty() && !loaded.offline)pages.put(key,ParsedPage(records,SystemClock.elapsedRealtime(),loaded))
        loaded
    }

    /** Network enrichment belongs to visible cards, so missing art never delays the whole page. */
    private val artworkRequests = Semaphore(3)
    private fun cachedArtwork(record: WatchHistoryEntity): String? =
        record.artworkPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 }?.absolutePath
            ?: ShowCandidate(record.title, record.subtitle).names().asReversed()
                .firstNotNullOfOrNull { artwork.cachedBackdrop(it) }?.absolutePath

    suspend fun artworkFor(record: WatchHistoryEntity): String? = withContext(Dispatchers.IO) {
        artworkRequests.withPermit {
            cachedArtwork(record) ?: artwork.resolve(ShowCandidate(record.title, record.subtitle).names())
                ?.artwork?.absolutePath
        }
    }

    suspend fun servicesFor(title: CatalogTitle, services: List<StreamingService>): List<StreamingService> =
        withContext(Dispatchers.IO) {
            title.history?.let { record -> return@withContext services.filter { it.app.packageName == record.packageName } }
            val country = json("${title.type}/${title.id}/watch/providers")?.optJSONObject("results")?.optJSONObject(region)
                ?: return@withContext emptyList()
            val available = country.optJSONArray("flatrate") ?: return@withContext emptyList()
            val ids = (0 until available.length()).map { available.optJSONObject(it)?.optInt("provider_id") }.toSet()
            services.filter { it.provider in ids }
        }

    private suspend fun discover(type: String, query: String, sort: String = "popularity.desc"): List<CatalogTitle> {
        val items = json("discover/$type?$query&sort_by=$sort")?.optJSONArray("results") ?: return emptyList()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val name = item.optString(if (type == "tv") "name" else "title")
            if (name.isBlank()) return@mapNotNull null
            fun image(key: String, size: String) = item.optString(key).takeIf { it.startsWith('/') }
                ?.let { "https://image.tmdb.org/t/p/$size$it" }
            val genres = item.optJSONArray("genre_ids")
            CatalogTitle(item.optInt("id"), type, name, item.optString("overview"),
                image("poster_path", "w342"), image("backdrop_path", "w780"),
                item.optString(if (type == "tv") "first_air_date" else "release_date").take(4),
                genres?.let { a -> (0 until a.length()).map { a.optInt(it) } }.orEmpty())
        }
    }

    private suspend fun json(path: String): JSONObject? {
        coroutineContext.ensureActive()
        val file = File(cache, "${region}_${path.hashCode()}.json")
        fun cached(): JSONObject? = runCatching { JSONObject(file.readText()) }.getOrNull()
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < 6 * 60 * 60_000L) return cached()
        if (!configured) return null
        val separator = if ('?' in path) '&' else '?'
        val connection = URL("https://api.themoviedb.org/3/$path${separator}api_key=${BuildConfig.TMDB_API_KEY}")
            .openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 5000; connection.readTimeout = 5000
            if (connection.responseCode != 200) { coroutineContext[LoadState]?.stale?.set(true); cached() }
            else {
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                coroutineContext.ensureActive()
                val result = JSONObject(response)
                file.writeText(response)
                // Bounded metadata cache, independent from the bounded image cache.
                cache.listFiles()?.sortedByDescending { it.lastModified() }?.drop(64)?.forEach { it.delete() }
                result
            }
        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (error: Exception) { coroutineContext[LoadState]?.stale?.set(true); cached() }
        finally { connection.disconnect() }
    }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun interleave(a: List<CatalogTitle>, b: List<CatalogTitle>): List<CatalogTitle> =
        (0 until maxOf(a.size, b.size)).flatMap { listOfNotNull(a.getOrNull(it), b.getOrNull(it)) }
}
