package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Статистика «Россия / зарубеж» (2.2.18–2.2.19). Цифры считает сервер; API
 * доступно только изнутри туннеля (вход Go-клиента 127.0.0.1:9123), ключ сервер
 * узнаёт по адресу в туннеле. Последний ответ хранится отдельно для каждого
 * профиля — для панели на главном экране и показа без подключения.
 */
object TrafficStatsClient {

    data class Split(
        val total: Long, val ru: Long, val foreign: Long,
        val ruIn: Long = 0, val ruOut: Long = 0, val foreignIn: Long = 0, val foreignOut: Long = 0,
    ) {
        val download: Long get() = ruIn + foreignIn
        val upload: Long get() = ruOut + foreignOut
    }

    data class Summary(
        val month: String,
        val method: String,
        val split: Split,
        /** Начало текущего периода (unix, с); 0 — сервер 2.2.18 (календарный месяц). */
        val periodStart: Long,
        val autoReset: Boolean,
        val updatedSec: Long,
        val savedMs: Long,
        /** День «2026-12-26» → трафик; пусто — сервер старше 2.2.51 или данных ещё нет. */
        val days: Map<String, Split> = emptyMap(),
    )

    data class Period(val id: String, val label: String, val start: Long, val end: Long, val methods: Map<String, Split>)

    data class AllStats(
        val primary: String,
        val autoReset: Boolean,
        val configs: List<Period>,
        val history: List<Period>,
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
    private const val TIMEOUT_MS = 8_000
    val METHODS = listOf("ip", "domain", "combined")

    /** Можно ли спросить сервер сейчас. */
    fun available(): Boolean = ProfileStatusClient.tunnelReady && TunnelManager.running.value

    private fun split(o: JSONObject?) = Split(
        o?.optLong("total") ?: 0L, o?.optLong("ru") ?: 0L, o?.optLong("foreign") ?: 0L,
        o?.optLong("ru_in") ?: 0L, o?.optLong("ru_out") ?: 0L, o?.optLong("foreign_in") ?: 0L, o?.optLong("foreign_out") ?: 0L,
    )

    internal fun parseMe(o: JSONObject, savedMs: Long) = Summary(
        month = o.optString("month"),
        method = o.optString("method"),
        split = split(o),
        periodStart = o.optLong("period_start"),
        autoReset = o.optBoolean("auto_reset", true),
        updatedSec = o.optLong("updated"),
        savedMs = savedMs,
        days = o.optJSONArray("days")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.associate { d ->
                val ruIn = d.optLong("ru_in"); val ruOut = d.optLong("ru_out")
                val foIn = d.optLong("foreign_in"); val foOut = d.optLong("foreign_out")
                d.optString("day") to Split(ruIn + ruOut + foIn + foOut, ruIn + ruOut, foIn + foOut, ruIn, ruOut, foIn, foOut)
            }
        }.orEmpty(),
    )

    private fun key(profileId: String) = "me_" + profileId.ifBlank { "_" }

    /** Последняя сохранённая сводка профиля (для показа без подключения). */
    fun cached(context: Context, profileId: String): Summary? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString(key(profileId), null) ?: return null
        return runCatching { parseMe(JSONObject(raw), p.getLong(key(profileId) + "_ms", 0L)) }.getOrNull()
    }

    private suspend fun request(path: String, token: String? = null, form: Map<String, String>? = null): JSONObject =
        withContext(Dispatchers.IO) {
            if (!available()) throw StatsException(NoTunnel)
            val conn = (URL("http://${ProfileStatusClient.TUNNEL_PROXY}$path").openConnection() as HttpURLConnection).let(ProfileStatusClient::withTunnelKey).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                if (token != null) setRequestProperty("Authorization", "Bearer $token")
                if (form != null) {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                }
            }
            try {
                form?.let { f ->
                    val body = f.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
                    runCatching { conn.outputStream.use { it.write(body.toByteArray()) } }.onFailure { throw StatsException(Unreachable) }
                }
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

    /** Своя статистика за текущий период (основной способ сервера); сохраняется для профиля. */
    suspend fun fetchMe(context: Context, profileId: String): Result<Summary> = runCatching {
        val o = request("/stats/me")
        val now = System.currentTimeMillis()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(key(profileId), o.toString()).putLong(key(profileId) + "_ms", now).apply()
        parseMe(o, now)
    }

    /** Токен admin API сервера, к которому сейчас подключены (раздел «Клиенты»). */
    suspend fun adminToken(context: Context): String? {
        val host = ProfileStatusClient.tunnelHost
        if (host.isBlank()) return null
        return com.wdtt.client.servers.OwnServerStore(context).all()
            .firstOrNull { it.host == host && it.adminToken.isNotBlank() }?.adminToken
    }

    private fun period(c: JSONObject): Period {
        val m = c.optJSONObject("methods")
        return Period(
            id = c.optString("id"),
            label = c.optString("label").ifBlank { c.optString("id") },
            start = c.optLong("start"),
            end = c.optLong("end"),
            methods = METHODS.associateWith { split(m?.optJSONObject(it)) },
        )
    }

    /** Текущие периоды всех ключей и архив сбросов. */
    suspend fun fetchAll(token: String): Result<AllStats> = runCatching {
        val o = request("/stats/all", token)
        fun list(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::period) } }.orEmpty()
        AllStats(o.optString("primary"), o.optBoolean("auto_reset", true), list("configs"), list("history"))
    }

    /** Сбросить вручную: один ключ (id) или все (null). */
    suspend fun reset(token: String, configId: String?): Result<Unit> = runCatching {
        request("/stats/reset", token, if (configId == null) mapOf("all" to "1") else mapOf("config" to configId))
        Unit
    }

    /** Автосброс 1-го числа для всех ключей. */
    suspend fun setAutoReset(token: String, on: Boolean): Result<Boolean> = runCatching {
        request("/stats/settings", token, mapOf("auto_reset" to if (on) "1" else "0")).optBoolean("auto_reset", on)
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

    /** Начало периода: «с 1 декабря» / «с 5 декабря, 14:20». */
    fun sinceTitle(startSec: Long): String {
        if (startSec <= 0) return ""
        val d = java.util.Date(startSec * 1000)
        val cal = java.util.Calendar.getInstance().apply { time = d }
        val midnight = cal.get(java.util.Calendar.HOUR_OF_DAY) == 0 && cal.get(java.util.Calendar.MINUTE) == 0
        val fmt = if (midnight) "d MMMM" else "d MMMM, HH:mm"
        return "с " + java.text.SimpleDateFormat(fmt, java.util.Locale("ru")).format(d)
    }

    /** Байты в ГБ с одним знаком: «12,3 ГБ»; меньше 1 ГБ — в МБ. */
    fun gb(bytes: Long): String = if (bytes in 1 until 1073741824L)
        String.format(java.util.Locale("ru"), "%d МБ", ((bytes + 524287) / 1048576).coerceAtLeast(1))
    else String.format(java.util.Locale("ru"), "%.1f ГБ", bytes / 1073741824.0)

    /** Доля в процентах. */
    fun percent(part: Long, total: Long): Int = if (total <= 0) 0 else ((part * 100 + total / 2) / total).toInt()
}
