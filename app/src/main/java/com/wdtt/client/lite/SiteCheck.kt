package com.wdtt.client.lite

import android.content.Context
import android.net.ConnectivityManager
import com.wdtt.client.NetworkDns
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * «Проверка сайтов» с причиной (2.2.13, идея из Rawline «Проверка доступности сервисов»):
 * для каждого сайта — напрямую через сеть оператора и через туннель, и почему не открылось:
 * DNS, соединение, TLS, сброс или зависание на 16–20 КБ (так режет ТСПУ).
 */
object SiteCheck {

    data class Site(val name: String, val url: String)

    val SITES = listOf(
        Site("YouTube", "https://www.youtube.com/"),
        Site("Instagram", "https://www.instagram.com/"),
        Site("Telegram", "https://web.telegram.org/"),
        Site("Discord", "https://discord.com/"),
        Site("Google", "https://www.google.com/"),
        Site("VK", "https://vk.com/"),
        Site("Яндекс", "https://ya.ru/"),
    )

    enum class Reason { OK, DNS, NO_CONNECT, TIMEOUT, TLS, RESET, STALL, CUT, HTTP, NO_ROUTE }

    data class Outcome(val reason: Reason, val ms: Long = 0, val bytes: Int = 0, val code: Int = 0) {
        val ok: Boolean get() = reason == Reason.OK
    }

    data class Row(val site: Site, val direct: Outcome?, val tunnel: Outcome?)

    /** Окно зависания ТСПУ: ответ обрывается, получив около 16–20 КБ. */
    internal const val STALL_MIN_BYTES = 12 * 1024
    internal const val STALL_MAX_BYTES = 26 * 1024
    private const val READ_LIMIT = 64 * 1024
    private const val TIMEOUT_MS = 6_000

    /** Причина по ошибке и числу полученных байт тела ответа. */
    internal fun classify(e: Throwable, bytes: Int, bodyStarted: Boolean): Reason = when {
        e is UnknownHostException -> Reason.DNS
        e is SocketTimeoutException && bodyStarted && bytes in STALL_MIN_BYTES..STALL_MAX_BYTES -> Reason.STALL
        e is SocketTimeoutException && bodyStarted -> Reason.CUT
        e is SocketTimeoutException -> Reason.TIMEOUT
        e is SSLException -> if (bodyStarted) Reason.CUT else Reason.TLS
        e is ConnectException -> Reason.NO_CONNECT
        e is NoRouteToHostException -> Reason.NO_ROUTE
        e is SocketException && (e.message.orEmpty().contains("reset", true) || e.message.orEmpty().contains("abort", true)) ->
            if (bodyStarted && bytes in STALL_MIN_BYTES..STALL_MAX_BYTES) Reason.STALL else Reason.RESET
        e is SocketException -> Reason.RESET
        else -> Reason.NO_CONNECT
    }

    /** Коротко по-русски для списка. */
    fun words(o: Outcome): String = when (o.reason) {
        Reason.OK -> "открывается за ${String.format(java.util.Locale("ru"), "%.1f", o.ms / 1000.0)} с"
        Reason.DNS -> "не нашёлся адрес (DNS)"
        Reason.NO_CONNECT -> "соединение не установлено"
        Reason.NO_ROUTE -> "нет маршрута"
        Reason.TIMEOUT -> "нет ответа (таймаут)"
        Reason.TLS -> "не прошло шифрованное соединение (TLS)"
        Reason.RESET -> "соединение сброшено"
        Reason.STALL -> "зависло на ${o.bytes / 1024} КБ — так режет оператор (ТСПУ)"
        Reason.CUT -> "ответ оборвался на ${o.bytes / 1024} КБ"
        Reason.HTTP -> "ответ HTTP ${o.code}"
    }

    suspend fun run(context: Context, tunnelUp: Boolean): List<Row> = coroutineScope {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm?.let { NetworkDns.underlyingNetwork(it) }
        // Внутренний прокси есть только в RAW; в остальных режимах через туннель проверить нечем.
        val proxy = if (tunnelUp && TunnelManager.isRawTunModeActive()) AppUpdate.TUNNEL_PROXY.split(':').let { Proxy(Proxy.Type.HTTP, InetSocketAddress(it[0], it[1].toInt())) } else null
        SITES.map { site ->
            async(Dispatchers.IO) {
                val direct = network?.let { n -> probe(site.url) { url -> n.openConnection(url) as HttpURLConnection } }
                val tunnel = proxy?.let { p -> probe(site.url) { url -> url.openConnection(p) as HttpURLConnection } }
                Row(site, direct, tunnel)
            }
        }.awaitAll().also { rows ->
            RawLog.add("[ПРОВЕРКА] Сайты: " + rows.joinToString("; ") { r ->
                "${r.site.name}: напрямую ${r.direct?.let { words(it) } ?: "—"}, через туннель ${r.tunnel?.let { words(it) } ?: "—"}"
            })
        }
    }

    private suspend fun probe(address: String, open: (URL) -> HttpURLConnection): Outcome = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        var bytes = 0
        var bodyStarted = false
        var conn: HttpURLConnection? = null
        try {
            conn = open(URL(address)).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                // Переадресация — уже ответ сайта; чужой адрес прокси не пропустит.
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0 Mobile Safari/537.36")
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            bodyStarted = true
            if (stream != null) {
                val buf = ByteArray(8192)
                while (bytes < READ_LIMIT) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    bytes += n
                }
                stream.close()
            }
            val ms = System.currentTimeMillis() - started
            if (code in 200..399 || code == 403 || code == 404) Outcome(Reason.OK, ms, bytes, code) else Outcome(Reason.HTTP, ms, bytes, code)
        } catch (e: Exception) {
            Outcome(classify(e, bytes, bodyStarted), System.currentTimeMillis() - started, bytes)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
