package com.wdtt.client.lite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL

/**
 * Есть ли у телефона интернет мимо туннеля (приложение само не идёт через
 * свой VPN). Журнал 09.12, второй телефон: Wi‑Fi подключён, Android считает
 * сеть рабочей, а все TURN VK по TCP и UDP — i/o timeout. Без этой проверки
 * клиент перезапускался «зомби», на перезапуске не находил DNS и выключал
 * VPN на 4–8 минут.
 *
 * Хватает ответа любого из адресов: при белых списках открыт VK и Яндекс.
 */
object InternetCheck {
    private val urls = listOf(
        "https://vk.com/",
        "https://ya.ru/",
        "http://connectivitycheck.gstatic.com/generate_204",
    )

    /** [network] — проверить именно эту сеть (2.2.63: Wi‑Fi, пока туннель идёт через мобильную). */
    suspend fun direct(timeoutMs: Int = 4_000, network: android.net.Network? = null): Boolean = withContext(Dispatchers.IO) {
        coroutineScope {
            urls.map { u -> async { reach(u, timeoutMs, network) } }.awaitAll().any { it }
        }
    }

    /** Ждёт, пока интернет появится, но не дольше [maxMs]. true — появился. */
    suspend fun waitFor(maxMs: Long, stepMs: Long = 3_000L, check: suspend () -> Boolean = { direct() }): Boolean =
        withTimeoutOrNull(maxMs) {
            while (!check()) delay(stepMs)
            true
        } ?: false

    private fun reach(url: String, timeoutMs: Int, network: android.net.Network?): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = ((network?.openConnection(URL(url)) ?: URL(url).openConnection()) as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                requestMethod = "HEAD"
                useCaches = false
            }
            conn.responseCode > 0
        } catch (_: Exception) {
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
