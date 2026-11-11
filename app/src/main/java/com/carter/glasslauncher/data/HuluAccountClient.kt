package com.carter.glasslauncher.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.carter.glasslauncher.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Experimental read-only account connection. Never requests playback or writes watch state. */
class HuluAccountClient(context: Context) {
    data class Link(val code: String, val serial: String)
    data class Profile(val id: String, val name: String)
    data class WatchItem(val title: String, val subtitle: String?, val progressPercent: Double?)

    private val appName = context.getString(R.string.app_name)
    private val directory = context.applicationContext.filesDir
    private val sessionFile = File(directory, "hulu-account.enc")
    private val diagnosticFile = File(directory, "hulu-feed-diagnostic.json")
    private var session: JSONObject? = null

    suspend fun isConnected(): Boolean = withContext(Dispatchers.IO) {
        loadSession()?.has("device_token") == true
    }

    suspend fun beginLink(): Link = withContext(Dispatchers.IO) {
        val serial = "0000" + UUID.randomUUID().toString().replace("-", "")
        val result = request("https://auth.hulu.com/v1/device/code/register", form = mapOf(
            "serial_number" to serial, "friendly_name" to appName
        ))
        Link(result.optString("code").takeIf { it.isNotBlank() }
            ?: error("Hulu did not return an activation code."), serial)
    }

    suspend fun completeLink(link: Link): Boolean = withContext(Dispatchers.IO) {
        val result = request("https://auth.hulu.com/v1/device/code/authenticate", form = mapOf(
            "code" to link.code, "serial_number" to link.serial, "device_id" to "166"
        ), allowPending = true)
        if (!result.has("device_token")) return@withContext false
        saveSession(result)
        true
    }

    suspend fun profiles(): List<Profile> = withContext(Dispatchers.IO) {
        val result = authorized("https://home.hulu.com/v2/users/self/profiles")
        val data = result.optJSONArray("data") ?: error("Hulu's profile response has changed.")
        (0 until data.length()).mapNotNull { index ->
            val row = data.optJSONObject(index) ?: return@mapNotNull null
            val id = row.optString("id").ifBlank { row.optString("profile_id") }
            if (id.isBlank()) null else Profile(id, row.optString("name", "Profile ${index + 1}"))
        }
    }

    suspend fun selectProfile(profile: Profile) = withContext(Dispatchers.IO) {
        val current = validSession()
        if (current.optString("profile_id") != profile.id) {
            val result = request("https://auth.hulu.com/v2/device/profiles/switch", form = mapOf(
                "device_token" to current.getString("device_token"), "profile_id" to profile.id, "pin" to ""
            ))
            val data = result.optJSONObject("data") ?: error("Hulu's profile response has changed.")
            if (data.optString("profile_id") != profile.id) error("Hulu could not select that profile. It may require a PIN.")
            saveSession(data)
        }
    }

    suspend fun keepWatching(): List<WatchItem> = withContext(Dispatchers.IO) {
        val home = authorized("https://discover.hulu.com/content/v5/view_hubs/home?limit=100&offset=0&schema=1&bowie_context=all")
        val components = home.optJSONArray("components") ?: error("Hulu's home response has changed.")
        val diagnostic = JSONObject().put("homeKeys", JSONArray(home.keys().asSequence().toList()))
        val collections = JSONArray()
        var selected: JSONObject? = null
        for (index in 0 until components.length()) {
            val row = components.optJSONObject(index) ?: continue
            val name = row.optString("name")
            val href = row.optString("href")
            val context = row.optJSONObject("personalization")?.optString("bowie_context").orEmpty()
            collections.put(JSONObject().put("name", name).put("href", href).put("context", context))
            val identity = "$name $href $context".lowercase()
            if (selected == null && listOf("keep watching", "continue watching", "keep-watching", "continue-watching", "keep_watching", "continue_watching").any(identity::contains)) {
                selected = row
            }
        }
        diagnostic.put("collections", collections)
        diagnosticFile.writeText(diagnostic.toString(2))
        val collection = selected ?: error("Connected, but Hulu hasn't exposed a recognizable Keep Watching collection.")
        val href = collection.optString("href")
        val source = if (href.isNotBlank()) {
            val url = URL(href)
            check(url.protocol == "https" && url.host == "discover.hulu.com") { "Hulu returned an unsupported collection address." }
            val separator = if (href.contains('?')) "&" else "?"
            authorized("$href${separator}limit=20&schema=1&bowie_context=all")
        } else collection
        val rows = source.optJSONArray("items") ?: error("Hulu's Keep Watching response has changed.")
        val itemDiagnostics = JSONArray()
        val eabs = (0 until rows.length()).mapNotNull { index ->
            rows.optJSONObject(index)?.optJSONObject("personalization")?.optString("eab")?.takeIf { it.isNotBlank() }
        }
        val states = if (eabs.isEmpty()) JSONObject() else {
            val result = authorized("https://discover.hulu.com/content/v5/me/state?schema=1&bowie_context=all&eab_ids=${encode(eabs.joinToString(","))}")
            JSONObject().also { lookup ->
                val items = result.optJSONArray("items") ?: JSONArray()
                for (index in 0 until items.length()) {
                    val state = items.optJSONObject(index) ?: continue
                    lookup.put(state.optString("eab_id"), state)
                }
            }
        }
        val items = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val visuals = row.optJSONObject("visuals")
            val headline = visuals?.opt("headline")
            val title = row.optString("name").ifBlank {
                if (headline is JSONObject) headline.optString("text") else headline as? String ?: ""
            }
            if (title.isBlank()) return@mapNotNull null
            val eab = row.optJSONObject("personalization")?.optString("eab").orEmpty()
            val state = states.optJSONObject(eab)
            val progress = state?.optDouble("progress_percentage", Double.NaN)?.takeIf { it.isFinite() && it in 0.0..100.0 }
            itemDiagnostics.put(JSONObject().put("title", title).put("rowKeys", JSONArray(row.keys().asSequence().toList()))
                .put("stateKeys", JSONArray(state?.keys()?.asSequence()?.toList() ?: emptyList<String>()))
                .put("progressPercent", progress ?: JSONObject.NULL))
            if (state?.optBoolean("is_completed") == true) return@mapNotNull null
            WatchItem(title, row.optString("series_name").takeIf { it.isNotBlank() }, progress)
        }
        diagnostic.put("items", itemDiagnostics)
        diagnosticFile.writeText(diagnostic.toString(2))
        items
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        session = null
        sessionFile.delete()
        diagnosticFile.delete()
    }

    private fun authorized(url: String): JSONObject = request(url, token = validSession().getString("user_token"))

    private fun validSession(): JSONObject {
        val current = loadSession() ?: error("Connect Hulu first.")
        if (current.optLong("valid_until") <= System.currentTimeMillis()) {
            val fresh = request("https://auth.hulu.com/v1/device/device_token/authenticate", form = mapOf(
                "action" to "token_refresh", "device_token" to current.getString("device_token")
            ))
            saveSession(fresh)
        }
        return session ?: error("Hulu's session could not be restored.")
    }

    private fun request(url: String, form: Map<String, String>? = null, token: String? = null, allowPending: Boolean = false): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "application/json")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (form != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connection.outputStream.use { output ->
                    output.write(form.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }.toByteArray(Charsets.UTF_8))
                }
            }
            val status = connection.responseCode
            val input = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = input?.bufferedReader()?.use { it.readText() }.orEmpty()
            val result = runCatching { JSONObject(body) }.getOrNull()
                ?: error("Hulu returned an unexpected response (HTTP $status).")
            if (allowPending && result.optInt("errorCode") == 1004) return JSONObject()
            if (status !in 200..299 || result.has("errorCode")) {
                error("Hulu could not complete the request (HTTP $status, code ${result.optInt("errorCode", 0)}).")
            }
            return result
        } finally { connection.disconnect() }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun loadSession(): JSONObject? {
        session?.let { return it }
        if (!sessionFile.exists()) return null
        return runCatching {
            val bytes = sessionFile.readBytes()
            check(bytes.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)).also { session = it }
        }.getOrElse { error("Hulu's saved connection could not be opened. Disconnect and link again.") }
    }

    private fun saveSession(data: JSONObject) {
        val previous = session
        check(data.optString("user_token").isNotBlank()) { "Hulu did not return an account session." }
        if (!data.has("device_token")) previous?.optString("device_token")?.let { data.put("device_token", it) }
        check(data.optString("device_token").isNotBlank()) { "Hulu did not return a device session." }
        data.put("valid_until", System.currentTimeMillis() + (data.optLong("expires_in", 300) - 30).coerceAtLeast(1) * 1_000)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(data.toString().toByteArray(Charsets.UTF_8))
        val temporary = File(directory, "hulu-account.enc.tmp")
        temporary.writeBytes(cipher.iv + encrypted)
        check(temporary.renameTo(sessionFile)) { "Could not save the Hulu connection." }
        session = data
    }

    companion object {
        private const val KEY_ALIAS = "glass_launcher_hulu_v1"
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/94.0.4606.81 Safari/537.36"
        private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    }
}
