package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.TunnelManager
import com.wdtt.client.WhitelistProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/** Чем было занято подключение: цвета ленты за день. */
enum class Uptime(internal val code: Char) {
    Off('x'),
    Works('u'),
    /** Работает, пока оператор пропускает только белые списки. */
    Lists('w'),
    /** Включено, но не работает: подключение, восстановление, нет сети. */
    Down('d'),
    /** Пауза в доверенной сети Wi‑Fi. */
    Paused('p');

    companion object {
        fun of(running: Boolean, connecting: Boolean, reconnecting: Boolean, paused: Boolean, live: Boolean, lists: Boolean) = when {
            !running && !connecting && !reconnecting -> Off
            paused -> Paused
            !running || connecting || reconnecting || !live -> Down
            lists -> Lists
            else -> Works
        }
    }
}

/** С момента [time] подключение было в состоянии [state]. */
data class UptimeMark(val time: Long, val state: Uptime)

data class UptimeSpan(val from: Long, val to: Long, val state: Uptime)

data class UptimeDay(val start: Long, val end: Long, val spans: List<UptimeSpan>, val drops: Int) {
    fun ms(vararg states: Uptime): Long = spans.filter { it.state in states }.sumOf { it.to - it.from }

    /**
     * Что было в момент [at]; [slop] — ширина пальца. Короткий участок рядом важнее длинного под
     * пальцем: иначе в обрыв на несколько секунд не попасть. Между участками VPN был отключён.
     */
    fun spanAt(at: Long, slop: Long, now: Long): UptimeSpan? {
        val last = minOf(end, now)
        if (at < start || at > last + slop) return null
        fun far(s: UptimeSpan) = maxOf(s.from - at, at - s.to, 0L)
        val near = spans.filter { far(it) <= slop }
        near.filter { it.to - it.from < 2 * slop }.minByOrNull(::far)?.let { return it }
        near.minByOrNull(::far)?.let { return it }
        val from = spans.lastOrNull { it.to <= at }?.to ?: start
        val to = spans.firstOrNull { it.from >= at }?.from ?: last
        return if (to > from) UptimeSpan(from, to, Uptime.Off) else null
    }
}

/** Отметки как данные, без Android: проверяется unit-тестами. */
object UptimeMarks {
    const val DAYS = 30
    private const val DROP_MS = 15_000L
    private const val KEEP_MS = (DAYS + 1) * 24 * 60 * 60_000L

    fun add(marks: List<UptimeMark>, state: Uptime, at: Long): List<UptimeMark> {
        // Часы перевели назад: записанное «в будущем» ещё не случилось.
        val kept = if (marks.isNotEmpty() && marks.last().time > at) marks.filter { it.time < at } else marks
        return if ((kept.lastOrNull()?.state ?: Uptime.Off) == state) kept else kept + UptimeMark(at, state)
    }

    /** Без отметок старше 31 дня; состояние, которое тянется из них, остаётся. */
    fun prune(marks: List<UptimeMark>, now: Long): List<UptimeMark> {
        val from = now - KEEP_MS
        val first = marks.indexOfLast { it.time <= from }
        if (first < 0) return marks
        val rest = marks.drop(first + 1)
        return if (marks[first].state == Uptime.Off) rest else listOf(UptimeMark(from, marks[first].state)) + rest
    }

    fun line(mark: UptimeMark) = "${mark.time} ${mark.state.code}\n"

    /** Нечитаемая строка пропускается: оборванный файл теряет одну отметку, а не историю. */
    fun read(text: String): List<UptimeMark> {
        val out = ArrayList<UptimeMark>()
        for (line in text.lineSequence()) {
            val parts = line.trim().split(' ')
            if (parts.size != 2 || parts[1].length != 1) continue
            val time = parts[0].toLongOrNull() ?: continue
            val state = Uptime.entries.find { it.code == parts[1][0] } ?: continue
            if (out.isNotEmpty() && out.last().time > time) continue
            out += UptimeMark(time, state)
        }
        return out
    }

    fun window(marks: List<UptimeMark>, start: Long, end: Long, now: Long): UptimeDay {
        val spans = marks.mapIndexedNotNull { i, m ->
            val from = maxOf(m.time, start)
            val to = minOf(marks.getOrNull(i + 1)?.time ?: now, end)
            if (m.state == Uptime.Off || to <= from) null else UptimeSpan(from, to, m.state)
        }
        // Обрыв — это «не работает» после работы: первое подключение и короткое
        // переподключение (смена мощности или профиля) не в счёт.
        val drops = marks.indices.count { i ->
            i > 0 && marks[i].state == Uptime.Down && marks[i].time in start until end &&
                (marks.getOrNull(i + 1)?.time ?: now) - marks[i].time >= DROP_MS &&
                marks[i - 1].state in setOf(Uptime.Works, Uptime.Lists)
        }
        return UptimeDay(start, end, spans, drops)
    }

    /** Дни от сегодняшнего назад, не раньше первой отметки. */
    fun days(marks: List<UptimeMark>, now: Long, zone: TimeZone = TimeZone.getDefault()): List<UptimeDay> {
        val first = marks.firstOrNull()?.time ?: return emptyList()
        val day = Calendar.getInstance(zone).apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val out = ArrayList<UptimeDay>()
        while (out.size < DAYS) {
            val start = day.timeInMillis
            val end = (day.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis
            out += window(marks, start, end, now)
            if (start <= first) break
            day.add(Calendar.DAY_OF_YEAR, -1)
        }
        return out
    }
}

/**
 * История подключения за 30 дней, только на этом телефоне: строка на каждую смену состояния.
 * По образцу qWDTT Client (UptimeLog.kt, GPL-3).
 */
object UptimeLog {
    private const val FILE = "uptime.log"
    /** Последний момент, когда открытое состояние точно длилось: процесс могут убить в любую минуту. */
    private const val ALIVE = "uptime.now"
    private const val ALIVE_MS = 60_000L
    /** Нет живых потоков меньше этого — не обрыв: клиент сообщает о них раз в несколько секунд. */
    private const val IDLE_MS = 5_000L

    private val state = MutableStateFlow<List<UptimeMark>>(emptyList())
    val marks: StateFlow<List<UptimeMark>> = state

    /** Был ли VPN включён в [at] — по файлу прошлого запуска, до его загрузки; null — неизвестно. */
    fun wasOn(context: Context, at: Long): Boolean? = runCatching {
        UptimeMarks.read(File(context.filesDir, FILE).readText()).lastOrNull { it.time <= at }?.let { it.state != Uptime.Off }
    }.getOrNull()

    @Synchronized
    private fun load(dir: File, now: Long) {
        runCatching {
            val file = File(dir, FILE)
            if (!file.exists()) return
            var marks = UptimeMarks.read(file.readText())
            val last = marks.lastOrNull()
            // Процесс убит при включённом VPN: состояние длилось до последней отметки «жив».
            if (last != null && last.state != Uptime.Off) {
                val alive = runCatching { File(dir, ALIVE).readText().trim().toLong() }.getOrNull() ?: last.time
                marks = marks + UptimeMark(alive.coerceIn(last.time, maxOf(last.time, now)), Uptime.Off)
            }
            state.value = UptimeMarks.prune(marks, now)
            write(dir, state.value)
        }
    }

    @Synchronized
    private fun mark(dir: File, to: Uptime, at: Long) {
        val before = state.value
        val after = UptimeMarks.add(before, to, at)
        if (after == before) return
        state.value = after
        runCatching {
            File(dir, ALIVE).writeText(at.toString())
            if (after.size == before.size + 1) File(dir, FILE).appendText(UptimeMarks.line(after.last())) else write(dir, after)
        }
    }

    private fun write(dir: File, marks: List<UptimeMark>) {
        val next = File(dir, "$FILE.new")
        next.writeText(marks.joinToString("") { UptimeMarks.line(it) })
        next.renameTo(File(dir, FILE))
    }

    private data class Facts(val now: Uptime, val idle: Boolean)

    /** Следит за туннелем всю жизнь процесса; вызывается один раз при запуске. */
    fun follow(context: Context, scope: CoroutineScope) {
        val dir = context.applicationContext.filesDir
        scope.launch(Dispatchers.IO) {
            load(dir, System.currentTimeMillis())
            launch {
                state.map { (it.lastOrNull()?.state ?: Uptime.Off) != Uptime.Off }.distinctUntilChanged().collectLatest { on ->
                    while (on) {
                        delay(ALIVE_MS)
                        runCatching { File(dir, ALIVE).writeText(System.currentTimeMillis().toString()) }
                    }
                }
            }
            val tunnel = combine(
                TunnelManager.running, TunnelManager.isConnecting, TunnelManager.isReconnecting, TunnelManager.trustedPause,
            ) { running, connecting, reconnecting, pause -> listOf(running, connecting, reconnecting, pause != null) }
            combine(
                tunnel, TunnelManager.activeWorkers.map { it > 0 }.distinctUntilChanged(), WhitelistProbe.status,
            ) { (running, connecting, reconnecting, paused), live, lists ->
                val now = Uptime.of(running, connecting, reconnecting, paused, live, lists == WhitelistProbe.Status.WHITELIST)
                Facts(now, idle = now == Uptime.Down && running && !connecting && !reconnecting)
            }.distinctUntilChanged().collectLatest { (now, idle) ->
                val at = System.currentTimeMillis()
                if (idle) delay(IDLE_MS)
                mark(dir, now, at)
            }
        }
    }
}
