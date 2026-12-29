package com.wdtt.client.lite

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.wdtt.client.BuildConfig
import com.wdtt.client.ProfilesStore
import kotlinx.coroutines.flow.first
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 2.2.41: раз в сутки, а с 2.2.52 и вскоре после сбоя отправляет на сервер сводку, сбои связи
 * и строки журнала об ошибках за 24 часа.
 * Адреса, сайты, ссылки и ключи вырезаются на телефоне.
 */
class DailyReportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        RawLog.init(ctx)
        val body = DailyReport.collect(ctx, Date())
        val report = "Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL} · OBS ${BuildConfig.VERSION_NAME}\n$body"
        // Первый сервер, который принял отчёт, — и достаточно.
        val sent = ProfilesStore(ctx).profiles.first().any {
            ProfileStatusClient.sendReport(ctx, it.peer, it.password, report)
        }
        if (sent) prefs(ctx).edit().putLong(KEY_SENT, System.currentTimeMillis()).apply()
        // После сбоя связи может не быть долго (отключение интернета): ждём до нескольких часов.
        val tries = if (INCIDENT in tags) 30 else 4
        return if (sent || runAttemptCount >= tries) Result.success() else Result.retry()
    }

    companion object {
        private const val INCIDENT = "incident-report"
        private const val KEY_SENT = "sent_ms"
        private const val SETTLE_MS = 3 * 60_000L
        private const val GAP_MS = 30 * 60_000L

        private fun prefs(context: Context) = context.getSharedPreferences("obs_reports", Context.MODE_PRIVATE)

        internal fun waitMs(now: Long, sent: Long): Long = maxOf(SETTLE_MS, (sent + GAP_MS - now).coerceAtMost(GAP_MS))

        /** Отчёт после сбоя, как только есть сеть; не чаще раза в 30 минут. */
        fun soon(context: Context) {
            val wait = waitMs(System.currentTimeMillis(), prefs(context).getLong(KEY_SENT, 0L))
            val request = OneTimeWorkRequestBuilder<DailyReportWorker>()
                .addTag(INCIDENT)
                .setInitialDelay(wait, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
                .build()
            try {
                WorkManager.getInstance(context).enqueueUniqueWork(INCIDENT, ExistingWorkPolicy.KEEP, request)
            } catch (_: IllegalStateException) {
                // WorkManager is not initialized (JVM tests).
            }
        }

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<DailyReportWorker>(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            try {
                WorkManager.getInstance(context)
                    .enqueueUniquePeriodicWork("daily-report", ExistingPeriodicWorkPolicy.KEEP, request)
            } catch (_: IllegalStateException) {
                // WorkManager is not initialized (JVM tests).
            }
        }
    }
}

internal object DailyReport {
    /** 100 тыс. знаков — не больше 200 КБ на сервере. */
    const val LIMIT = 100_000
    const val SUMMARY = "[СВОДКА] "
    private const val DAY_MS = 24 * 3_600_000L
    private const val MINUTE = "yyyy/MM/dd HH:mm".length
    private const val STAMP = "yyyy/MM/dd HH:mm:ss".length
    private val numbers = Regex("""[#\d.,×\s…]+""")

    private val wanted = Regex(
        """ОШИБКА|\bERR|error|failed|exception|ОБРЫВ|ТУННЕЛЬ]|ПОТЕРИ]|ПЛАВНОСТЬ].*(?:дольше 3 с|без ответа): [1-9]|событий сети \d{4,}|остановлен|не отвечает|не удал|не заверш|таймаут|timeout|СХЕМА|АВТО]|ДИАГ] Итог|\[СИСТЕМА]|\[ИТОГ]|\[СТОП]|\[ЖУРНАЛ]|\[UPDATE] (?:install|[\d.]+ installed|фоновая|VPN после)|клиент завершился|запуск клиента|включил белые списки|белые списки сняты|у оператора белые списки|белых списков нет|МАРШРУТ] (?:Через VK|Напрямую)""",
        RegexOption.IGNORE_CASE,
    )
    private val url = Regex("""\b[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")
    private val secret = Regex("""((?:password|пароль|token|hash|хеш|key|ключ)\s*[=:]\s*)\S+""", RegexOption.IGNORE_CASE)
    private val wifi = Regex("""((?:SSID|Wi-Fi)[^«"\n]*[«"])[^»"\n]*""")
    private val ip4 = Regex("""\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?""")
    private val ip6 = Regex("""\b[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{0,4}){3,}""")
    private val host = Regex("""(?<![\p{L}\d_.-])(?:[\p{L}\d_-]+\.)+\p{L}{2,}(?::\d+)?(?:/\S*)?""")
    private val token = Regex("""(?=[A-Za-z_+=-]*\d)[A-Za-z0-9_+=-]{20,}""")

    fun mask(line: String): String = line
        .replace(url, "<ссылка>")
        .replace(secret, "$1<x>")
        .replace(wifi, "$1<x>")
        .replace(ip4, "<ip>")
        .replace(ip6, "<ip>")
        .replace(host) { m -> if (m.value.endsWith("Exception") || m.value.endsWith("Error")) m.value else "<сайт>" }
        .replace(token, "<x>")

    private fun dayAgo(now: Date): String =
        SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US).format(Date(now.time - DAY_MS))

    /** Строки не раньше [from]; отметки «=====» без даты относятся к строке перед ними. */
    fun since(lines: Sequence<String>, from: String): Sequence<String> {
        var inside = false
        return lines.filter {
            if (it.length > from.length && it[0].isDigit()) inside = it.substring(0, from.length) >= from
            inside && (it.startsWith("=====") || it.firstOrNull()?.isDigit() == true)
        }
    }

    /** Одинаковые с точностью до чисел строки одной минуты — одной строкой с числом повторов. */
    fun collapse(lines: List<String>): List<String> {
        val out = ArrayList<String>()
        val count = ArrayList<Int>()
        val seen = HashMap<String, Int>()
        var minute = ""
        for (line in lines) {
            if (line.startsWith("=====")) { out += line; count += 1; continue }
            val m = line.take(MINUTE)
            if (m != minute) { minute = m; seen.clear() }
            val key = line.drop(STAMP).replace(numbers, "")
            val at = seen[key]
            if (at != null) count[at]++ else { seen[key] = out.size; out += line; count += 1 }
        }
        return out.mapIndexed { i, l -> if (count[i] > 1) "$l ×${count[i]}" else l }
    }

    /** Строки об ошибках, белых списках и смене маршрута за последние 24 часа. */
    fun errors(log: String, now: Date): List<String> =
        since(log.lineSequence(), dayAgo(now))
            .filter { wanted.containsMatchIn(it) && !it.contains(Incidents.TAG) && !it.contains(Incidents.END_TAG) }
            .map(::mask).toList().let(::collapse)

    private val smooth = Regex(
        """ПЛАВНОСТЬ].*ответов (\d+), дольше 1 с: (\d+), дольше 3 с: (\d+), без ответа: (\d+).*повторы: к серверу (\d+) из (\d+), от сервера (\d+) из (\d+)""" +
            """(?: \| от сервера не по порядку (\d+), копий (\d+))? \| не поместилось в очередь: к серверу (\d+), от сервера (\d+)""",
    )
    private val events = Regex("""событий сети (\d+)""")

    /** 2.2.57: итог за сутки — и для спокойного дня, в журнал ошибок попадают только плохие минуты. */
    fun smoothDay(log: String, now: Date): String {
        val sum = LongArray(12)
        var lines = 0
        var net = 0L
        for (line in since(log.lineSequence(), dayAgo(now))) {
            events.find(line)?.let { net += it.groupValues[1].toLong() }
            val m = smooth.find(line) ?: continue
            lines++
            for (i in sum.indices) sum[i] += m.groupValues[i + 1].toLongOrNull() ?: 0L // до 2.2.62 порядка и копий в строке нет
        }
        val head = if (lines == 0) "нет данных" else
            "ответов ${sum[0]}, дольше 1 с: ${sum[1]}, дольше 3 с: ${sum[2]}, без ответа: ${sum[3]}" +
                " · повторы: к серверу ${sum[4]} из ${sum[5]}, от сервера ${sum[6]} из ${sum[7]}" +
                " · от сервера не по порядку ${sum[8]}, копий ${sum[9]}" +
                " · не поместилось в очередь: к серверу ${sum[10]}, от сервера ${sum[11]}"
        return "Плавность за сутки: $head · событий сети $net"
    }

    private val memory = Regex("""память: приложение (\d+) МБ \(([^)]*)\), клиент (\d+) МБ""")

    /** 2.2.60: память за сутки — среднее и пик, разбивка в момент пика приложения. */
    fun memoryDay(log: String, now: Date): String {
        val all = since(log.lineSequence(), dayAgo(now)).mapNotNull { memory.find(it)?.groupValues }.toList()
        val peak = all.maxByOrNull { it[1].toInt() } ?: return "Память за сутки: нет данных"
        val app = all.map { it[1].toInt() }
        val client = all.map { it[3].toInt() }
        return "Память за сутки: приложение ${app.sum() / app.size} МБ, пик ${peak[1]} (${peak[2]}) · " +
            "клиент ${client.sum() / client.size} МБ, пик ${client.max()}"
    }

    /** Сводка первой строкой: по ней сервер строит таблицу пользователей (client_reports.go). */
    fun build(summary: String, extra: String, incidents: String, errors: List<String>): String {
        val head = "$SUMMARY$summary\n" + extra.take(LIMIT / 5) +
            "--- Сбои связи\n" + incidents.takeLast(LIMIT / 2).ifEmpty { "нет" } + "\n--- Журнал: ошибки за сутки\n"
        return head + errors.joinToString("\n").ifEmpty { "нет" }.takeLast(LIMIT - head.length)
    }

    fun summary(day: UptimeDay, incidents: Int, power: String?, restricted: Boolean?, crashed: Boolean, route: String? = null): String = listOfNotNull(
        "сбоев связи: $incidents",
        "VPN работал ${SessionSummary.duration(day.ms(Uptime.Works, Uptime.Lists))}",
        "в белых списках ${SessionSummary.duration(day.ms(Uptime.Lists))}",
        "без связи ${SessionSummary.duration(day.ms(Uptime.Down))}",
        "обрывов ${day.drops}",
        power?.let { "мощность $it" },
        restricted?.let { if (it) "работа в фоне ограничена" else "работа в фоне разрешена" },
        if (crashed) "было падение приложения" else null,
        // 2.2.71: как идёт трафик сейчас (WARP, через VK Teams, напрямую…) — для карточки ключа у админа.
        route?.takeIf { it.isNotBlank() }?.let { "маршрут: $it" },
    ).joinToString(" · ")

    suspend fun collect(context: Context, now: Date): String {
        val incidents = Incidents.read(context, dayAgo(now))
        val crash = CrashLog.recent(context, now.time - DAY_MS)
        val restricted = runCatching {
            !context.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
        }.getOrNull()
        val summary = summary(
            UptimeMarks.window(UptimeLog.marks.value, now.time - DAY_MS, now.time, now.time),
            Regex.fromLiteral(Incidents.TAG).findAll(incidents).count(),
            EnergyStats.samples(context).lastOrNull()?.power, restricted, crash != null,
            com.wdtt.client.TunnelManager.route.value,
        )
        val extra = buildString {
            EnergyStats.daySummary(context).trim().takeIf { it.isNotEmpty() }?.let { appendLine("Батарея: $it") }
            appendLine(smoothDay(RawLog.fullText(), now))
            appendLine(memoryDay(RawLog.fullText(), now))
            if (crash != null) appendLine("--- Падение приложения\n" + crash.lines().take(40).joinToString("\n", transform = ::mask))
        }
        return build(summary, extra, incidents, errors(RawLog.fullText(), now))
    }
}
