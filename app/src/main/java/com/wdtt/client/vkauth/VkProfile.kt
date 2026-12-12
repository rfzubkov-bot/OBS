package com.wdtt.client.vkauth

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** The signed-in VK account: id, name and photo, shown in Settings. */
data class VkProfile(val id: Long, val name: String, val photoUrl: String)

/**
 * Reads the signed-in account through the same web token the app uses for calls
 * (users.get of the token owner). The answer and the photo are kept on the device,
 * so Settings shows them at once and asks VK again at most every few hours.
 */
object VkProfiles {
    private const val PREFS = "vk_profile"
    private const val API_V = "5.282"
    private const val REFRESH_MS = 6 * 60 * 60_000L
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun photoFile(context: Context) = File(context.cacheDir, "vk_profile_photo.jpg")

    fun cached(context: Context): VkProfile? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = p.getLong("id", 0L)
        if (id <= 0) return null
        return VkProfile(id, p.getString("name", "").orEmpty(), p.getString("photo", "").orEmpty())
    }

    fun cachedPhoto(context: Context): Bitmap? =
        photoFile(context).takeIf { it.isFile && it.length() > 0 }
            ?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() }

    /** Forgets the account (sign-out). */
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        photoFile(context).delete()
    }

    /** Asks VK for the account when the stored one is old or missing. Null if VK did not answer. */
    suspend fun refresh(context: Context, force: Boolean = false): VkProfile? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = cached(app)
        if (!force && stored != null && System.currentTimeMillis() - prefs.getLong("at", 0L) < REFRESH_MS) {
            return@withContext stored
        }
        val token = VkWebCalls.token(app).first ?: VkWebCalls.tokenInWebView(app).first
            ?: return@withContext stored
        val fresh = fetch(token) ?: return@withContext stored
        if (fresh.photoUrl.isNotBlank() && (fresh.photoUrl != stored?.photoUrl || cachedPhoto(app) == null)) {
            download(fresh.photoUrl, photoFile(app))
        }
        prefs.edit()
            .putLong("id", fresh.id)
            .putString("name", fresh.name)
            .putString("photo", fresh.photoUrl)
            .putLong("at", System.currentTimeMillis())
            .apply()
        fresh
    }

    private fun fetch(token: VkWebCalls.Token): VkProfile? {
        for (host in listOf("api.${token.domain}", "web.api.${token.domain}")) {
            try {
                val req = Request.Builder()
                    .url("https://$host/method/users.get?v=$API_V")
                    .post(
                        FormBody.Builder()
                            .add("access_token", token.value)
                            .add("fields", "photo_100")
                            .add("v", API_V)
                            .build()
                    )
                    .header("User-Agent", UA)
                    .header("Origin", "https://${token.domain}")
                    .header("Referer", "https://${token.domain}/")
                    .build()
                val text = http.newCall(req).execute().use { it.body?.string().orEmpty() }
                val user = JSONObject(text).optJSONArray("response")?.optJSONObject(0) ?: continue
                val id = user.optLong("id", 0L)
                if (id <= 0) continue
                val name = listOf(user.optString("first_name"), user.optString("last_name"))
                    .filter { it.isNotBlank() }.joinToString(" ")
                return VkProfile(id, name, user.optString("photo_100"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // next host
            }
        }
        return null
    }

    private fun download(url: String, target: File) {
        try {
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            http.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: return
                if (!resp.isSuccessful || bytes.isEmpty()) return
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(target)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
}
