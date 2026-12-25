package com.wdtt.client.lite

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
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
 * 2.2.41: раз в сутки отправляет на сервер строки журнала об ошибках за 24 часа.
 * Адреса, сайты, ссылки и ключи вырезаются на телефоне.
 */
class DailyReportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        RawLog.init(ctx)
        val body = DailyReport.build(RawLog.fullText(), Date()) ?: return Result.success()
        val report = "Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL} · OBS ${BuildConfig.VERSION_NAME}\n$body"
        // Первый сервер, который принял отчёт, — и достаточно.
        val sent = ProfilesStore(ctx).profiles.first().any {
            ProfileStatusClient.sendReport(ctx, it.peer, it.password, report)
        }
        return if (sent || runAttemptCount >= 4) Result.success() else Result.retry()
    }

    companion object {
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

    private val wanted = Regex(
        """ОШИБКА|\bERR|error|failed|exception|ОБРЫВ|ТУННЕЛЬ]|ПОТЕРИ]|остановлен|не отвечает|не удал|не заверш|таймаут|timeout|СХЕМА|АВТО]|ДИАГ] Итог|включил белые списки|белые списки сняты|у оператора белые списки|белых списков нет|МАРШРУТ] (?:Через VK|Напрямую)""",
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

    /** Строки об ошибках, белых списках и смене маршрута за последние 24 часа; null, если их нет. */
    fun build(log: String, now: Date): String? {
        val from = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US).format(Date(now.time - 24 * 3_600_000L))
        val lines = log.lineSequence()
            .filter { it.length > from.length && it[0].isDigit() && it.substring(0, from.length) >= from }
            .filter { wanted.containsMatchIn(it) }
            .map(::mask)
            .toList()
        if (lines.isEmpty()) return null
        return lines.joinToString("\n").takeLast(LIMIT)
    }
}
