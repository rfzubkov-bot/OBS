package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Профиль WARP (2.2.60, план п. 48): телефон сам регистрирует аккаунт в Cloudflare,
 * сервер и ключ OBS не нужны. Аккаунт хранится в профиле ссылкой warp://
 * (разбирает go_client/warp_awg.go).
 */
object WarpRegistration {
    private const val API = "https://api.cloudflareclient.com/v0a2158/reg"
    private const val PORT = 2408

    /** Сначала напрямую; если оператор закрыл адрес, а VPN работает — через туннель. */
    suspend fun register(): Result<ConnectionProfile> = withContext(Dispatchers.IO) {
        val keys = KeyPair()
        var last: Throwable = IllegalStateException("no route")
        for (route in AppUpdate.routes().sortedBy { it != Proxy.NO_PROXY }) {
            runCatching {
                val link = link(keys.privateKey, request(keys.publicKey, route)) ?: error("no config")
                ProxyLinks.profile(link) ?: error("bad link")
            }.onSuccess { return@withContext Result.success(it) }.onFailure {
                last = it
                RawLog.add("[WARP] Регистрация ${if (route == Proxy.NO_PROXY) "напрямую" else "через туннель"}: ${it.javaClass.simpleName}")
            }
        }
        Result.failure(last)
    }

    private fun request(publicKey: Key, route: Proxy): String {
        val conn = URL(API).openConnection(route) as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("User-Agent", "okhttp/3.12.1")
            conn.setRequestProperty("CF-Client-Version", "a-6.30-2158")
            val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
            val body = JSONObject()
                .put("install_id", "").put("fcm_token", "").put("tos", now)
                .put("key", publicKey.toBase64())
                .put("type", "Android").put("model", "PC").put("locale", "en_US").put("warp_enabled", true)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            conn.disconnect()
        }
    }

    /** Ссылка профиля из ответа Cloudflare; null — в ответе нет настроек. */
    internal fun link(privateKey: Key, response: String): String? = runCatching {
        val config = JSONObject(response).getJSONObject("config")
        val peer = config.getJSONArray("peers").getJSONObject(0)
        // В ответе «адрес:0»: порт выбирает клиент.
        val host = peer.getJSONObject("endpoint").getString("v4").substringBefore(':')
        val ip = config.getJSONObject("interface").getJSONObject("addresses").getString("v4")
        if (host.isBlank() || ip.isBlank()) return null
        "warp://${url64(privateKey.toBase64())}@$host:$PORT?pub=${url64(Key.fromBase64(peer.getString("public_key")).toBase64())}&ip=$ip#WARP"
    }.getOrNull()

    private fun url64(base64: String) = base64.replace('+', '-').replace('/', '_').trimEnd('=')
}
