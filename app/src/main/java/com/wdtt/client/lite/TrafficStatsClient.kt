package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Статистика «Россия / зарубеж» за месяц (2.2.18). Цифры считает сервер; API
 * доступно только изнутри туннеля (вход Go-клиента 127.0.0.1:9123), ключ сервер
 * узнаёт по адресу в туннеле. Последний ответ хранится для показа без подключения.
 */
object TrafficStatsClient {

    data class Split(val total: Long, val ru: Long, val foreign: Long)

    data class Summary(
        val month: String,
        val method: String,
        val split: Split,
        val updatedSec: Long,
        val savedMs: Long,
    )

    data class ConfigRow(val id: String, val label: String, val methods: Map<String, Split>)

    data class AllStats(
        val month: String,
        val months: List<String>,
        val primary: String,
        val configs: List<ConfigRow>,
    )

    sealed interface Failure
    /** Туннель не подключён или идёт без входа в API. */
    object NoTunnel : Failure
    /** Сервер без статистики (старая версия или выключена). */
    object NotSupported : Failure
    /** Сеть или сервер не ответили. */
    object Unreachable : Failure

    class StatsException(val failure: Failure) : Exception()

    private const val PREFS = "obs_traffic_stats"
    private const val KEY_ME = "me"
    private const val KEY_SAVED = "saved_ms"
    private const val TIMEOUT_MS = 8_000

    /** Можно ли спросить сервер сейчас. */
    fun available(): Boolean = ProfileStatusClient.tunnelReady && TunnelManager.running.value

    private fun split(o: JSONObject?) = Split(
        o?.optLong("total") ?: 0L,
        o?.optLong("ru") ?: 0L,
        o?.optLong("foreign") ?: 0L,
    )

    private fun parseMe(o: JSONObject, savedMs: Long) = Summary(
        month = o.optString("month"),
        method = o.optString("method"),
        split = split(o),
        updatedSec = o.optLong("updated"),
        savedMs = savedMs,
    )

    /** Последняя сохранённая сводка (для показа без подключения). */
    fun cached(context: Context): Summary? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString(KEY_ME, null) ?: return null
        return runCatching { parseMe(JSONObject(raw), p.getLong(KEY_SAVED, 0L)) }.getOrNull()
    }

    private suspend fun get(path: String, token: String? = null): JSONObject = withContext(Dispatchers.IO) {
        if (!available()) throw StatsException(NoTunnel)
        val conn = (URL("http://${ProfileStatusClient.TUNNEL_PROXY}$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            val code = runCatching { conn.responseCode }.getOrElse { throw StatsException(Unreachable) }
            when (code) {
                200 -> JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                404 -> throw StatsException(NotSupported)
                else -> throw StatsException(Unreachable)
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Своя статистика за текущий месяц (основной способ сервера). */
    suspend fun fetchMe(context: Context): Result<Summary> = runCatching {
        val o = get("/stats/me")
        val now = System.currentTimeMillis()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ME, o.toString()).putLong(KEY_SAVED, now).apply()
        parseMe(o, now)
    }

    /** Токен admin API сервера, к которому сейчас подключены (экран «Клиенты»). */
    suspend fun adminToken(context: Context): String? {
        val host = ProfileStatusClient.tunnelHost
        if (host.isBlank()) return null
        return com.wdtt.client.servers.OwnServerStore(context).all()
            .firstOrNull { it.host == host && it.adminToken.isNotBlank() }?.adminToken
    }

    /** Все ключи сервера, все способы, за месяц (null — текущий). */
    suspend fun fetchAll(token: String, month: String?): Result<AllStats> = runCatching {
        val q = if (month.isNullOrBlank()) "" else "?month=$month"
        val o = get("/stats/all$q", token)
        val months = o.optJSONArray("months")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        val list = o.optJSONArray("configs")
        val configs = (0 until (list?.length() ?: 0)).mapNotNull { i ->
            val c = list?.optJSONObject(i) ?: return@mapNotNull null
            val m = c.optJSONObject("methods")
            ConfigRow(
                id = c.optString("id"),
                label = c.optString("label").ifBlank { c.optString("id") },
                methods = listOf("ip", "domain", "combined").associateWith { split(m?.optJSONObject(it)) },
            )
        }
        AllStats(o.optString("month"), months, o.optString("primary"), configs)
    }

    private val MONTHS = listOf(
        "Январь", "Февраль", "Март", "Апрель", "Май", "Июнь",
        "Июль", "Август", "Сентябрь", "Октябрь", "Ноябрь", "Декабрь",
    )

    /** «2026-12» → «Декабрь 2026». */
    fun monthTitle(key: String): String {
        val parts = key.split("-")
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return key
        return "${MONTHS.getOrElse(m - 1) { key }} ${parts[0]}"
    }

    /** Байты в ГБ с одним знаком: «12,3 ГБ». */
    fun gb(bytes: Long): String = String.format(java.util.Locale("ru"), "%.1f ГБ", bytes / 1073741824.0)

    /** Доля в процентах. */
    fun percent(part: Long, total: Long): Int = if (total <= 0) 0 else ((part * 100 + total / 2) / total).toInt()
}
