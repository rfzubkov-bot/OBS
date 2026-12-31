package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.NetTypeProbe
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelManager
import com.wdtt.client.WhitelistProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 2.2.52: итог каждого неудачного подключения и обрыва — строка с этапом, сетью и причиной
 * и журнал за минуту до него. Хранится отдельно от журнала: очистка журнала его не стирает.
 */
object Incidents {
    const val TAG = "[СБОЙ СВЯЗИ]"
    const val END_TAG = "[СБОЙ ЗАКОНЧИЛСЯ]"
    private const val FILE = "incidents.log"
    private const val KEEP_CHARS = 120_000
    /** Короткое переподключение (смена мощности или профиля) — не сбой. */
    private const val FACTS_AFTER_MS = 15_000L
    /** Подключение, которое удалось быстрее, — обычное. */
    internal const val SLOW_CONNECT_MS = 40_000L
    /** Дольше — записываем, не дожидаясь конца: процесс могут остановить. */
    private const val STILL_AFTER_MS = 60_000L
    private const val BEFORE_MS = 60_000L
    private const val CONTEXT_LINES = 60

    private class Episode(val since: Long, val drop: Boolean) {
        @Volatile var facts = ""
        @Volatile var context: List<String> = emptyList()
        @Volatile var written = false
    }

    private fun stampFormat() = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)

    fun follow(context: Context, scope: CoroutineScope) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            var open: Episode? = null
            UptimeLog.marks.map { it.takeLast(2) }.distinctUntilChanged().collectLatest { marks ->
                val last = marks.lastOrNull() ?: return@collectLatest
                if (last.state != Uptime.Down) {
                    val e = open ?: return@collectLatest
                    open = null
                    finish(app, e, last)
                    return@collectLatest
                }
                val before = marks.getOrNull(marks.size - 2)?.state
                val e = Episode(last.time, drop = before == Uptime.Works || before == Uptime.Lists)
                delay(FACTS_AFTER_MS - (System.currentTimeMillis() - last.time).coerceIn(0L, FACTS_AFTER_MS))
                e.facts = facts(app)
                e.context = contextLines(RawLog.snapshot(), last.time)
                open = e
                e.facts += " · сервер напрямую: " + serverAnswer(app)
                delay((STILL_AFTER_MS - (System.currentTimeMillis() - last.time)).coerceAtLeast(0L))
                e.written = true
                write(app, line(e.since, e.drop, System.currentTimeMillis() - e.since, "продолжается", e.facts), e.context)
            }
        }
    }

    private fun finish(app: Context, e: Episode, end: UptimeMark) {
        val ms = end.time - e.since
        val works = end.state == Uptime.Works || end.state == Uptime.Lists
        val result = when {
            works -> "связь есть"
            end.state == Uptime.Paused -> "пауза в доверенной сети"
            else -> "VPN отключён без подключения"
        }
        if (e.written) {
            write(app, "${stampFormat().format(Date(end.time))} $END_TAG через ${SessionSummary.duration(ms)} · $result", emptyList())
        } else if (end.state == Uptime.Paused && weakPause(RawLog.snapshot(), e.since)) {
            // 3.0.7: VPN сам встал на паузу в слабой сети — это не сбой.
        } else if (counts(e.drop, works, ms)) {
            write(app, line(e.since, e.drop, ms, result, e.facts), e.context)
        }
    }

    /** С начала эпизода клиент встал на паузу из-за слабой сети. */
    internal fun weakPause(log: List<String>, since: Long): Boolean =
        DailyReport.since(log.asSequence(), stampFormat().format(Date(since))).any { "Слабая сеть (" in it }

    internal fun counts(drop: Boolean, works: Boolean, ms: Long): Boolean =
        ms >= if (works && !drop) SLOW_CONNECT_MS else FACTS_AFTER_MS

    internal fun line(since: Long, drop: Boolean, ms: Long, result: String, facts: String): String =
        "${stampFormat().format(Date(since))} $TAG ${if (drop) "обрыв" else "подключение"} · " +
            "длительность ${SessionSummary.duration(ms)} · итог: $result · $facts"

    /** Журнал с минуты до [since]; повторы свёрнуты, адреса скрыты. */
    internal fun contextLines(log: List<String>, since: Long): List<String> {
        val from = stampFormat().format(Date(since - BEFORE_MS))
        return DailyReport.collapse(DailyReport.since(log.asSequence(), from).map(DailyReport::mask).toList())
            .takeLast(CONTEXT_LINES)
    }

    private fun facts(context: Context): String {
        val pipeline = TunnelManager.connectionPipeline.value
        val step = pipeline.failed ?: pipeline.current
        val net = when (NetTypeProbe.current(context)) {
            NetTypeProbe.CELL -> "мобильная"
            NetTypeProbe.WIFI -> "Wi‑Fi"
            NetTypeProbe.OTHER -> "другая"
            else -> "нет"
        }
        val operator = SimOperator.displayName(context).ifEmpty { "неизвестен" }
        val lists = when (WhitelistProbe.status.value) {
            WhitelistProbe.Status.WHITELIST -> "да"
            WhitelistProbe.Status.OPEN -> "нет"
            WhitelistProbe.Status.UNKNOWN -> "не проверено"
        }
        val probe = WhitelistProbe.details.value?.takeIf { System.currentTimeMillis() - it.checkedAtMs < 10 * 60_000L }
        val vk = when {
            probe == null -> "не проверено"
            "VK" in probe.available -> "отвечает"
            "VK" in probe.unavailable -> "не отвечает"
            else -> "не проверено"
        }
        val why = TunnelManager.linkProblem.value ?: TunnelManager.lastFatalError.value
        return listOfNotNull(
            "этап: ${step?.let(ConnectionStages::title) ?: "нет"}",
            "сеть: $net",
            "оператор: $operator",
            LinkHistory.readDbm(context)?.let { "сигнал: $it дБм" },
            "белые списки: $lists",
            "VK: $vk",
            why?.let { "причина: ${DailyReport.mask(it)}" },
        ).joinToString(" · ")
    }

    private suspend fun serverAnswer(context: Context): String = runCatching {
        val id = SettingsStore(context).currentProfileId.first()
        val peer = ProfilesStore(context).profiles.first().firstOrNull { it.id == id }?.peer.orEmpty()
        when {
            peer.isBlank() -> "не проверено"
            ProfileStatusClient.directReach(peer) == ProfileStatusClient.DirectReach.OK -> "отвечает"
            InternetCheck.direct() -> "не отвечает, интернет есть"
            else -> "не отвечает, интернета нет"
        }
    }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else "не проверено" }

    @Synchronized
    private fun write(context: Context, head: String, lines: List<String>) {
        RawLog.add(head)
        runCatching {
            val file = File(context.filesDir, FILE)
            val text = (if (file.isFile) file.readText() else "") + head + "\n" + lines.joinToString("") { "    $it\n" }
            val next = File(context.filesDir, "$FILE.new")
            next.writeText(if (text.length > KEEP_CHARS) text.takeLast(KEEP_CHARS / 2).substringAfter('\n') else text)
            next.renameTo(file)
        }.onFailure { RawLog.add("[ЖУРНАЛ] Сбой не записан: ${it.javaClass.simpleName}") }
        DailyReportWorker.soon(context)
    }

    /** Сбои с [from] («yyyy/MM/dd HH:mm:ss») вместе с их журналом. */
    @Synchronized
    fun read(context: Context, from: String): String = runCatching {
        val file = File(context.filesDir, FILE)
        if (!file.isFile) return ""
        since(file.readLines(), from)
    }.getOrDefault("")

    internal fun since(lines: List<String>, from: String): String {
        val first = lines.indexOfFirst { it.isNotEmpty() && it[0].isDigit() && it >= from }
        return if (first < 0) "" else lines.drop(first).joinToString("\n")
    }
}
