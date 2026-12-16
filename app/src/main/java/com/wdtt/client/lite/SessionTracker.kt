package com.wdtt.client.lite

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Сеанс подключения для пользователя (2.2.21): от подключения до отключения
 * пользователем. Перезапуски потоков, смена сети и паузы внутри сеанса — это
 * перерывы: время и трафик сеанса при них не обнуляются. Go-клиент считает
 * трафик заново с каждого запуска, поэтому прошлые запуски копятся в базе.
 *
 * Без Android-зависимостей — проверяется unit-тестами.
 */
object SessionTracker {

    /** Перерыв в подключении внутри сеанса. end = 0 — ещё идёт. */
    data class Break(val startMs: Long, val endMs: Long, val reason: String) {
        fun durationMs(nowMs: Long): Long = ((if (endMs > 0) endMs else nowMs) - startMs).coerceAtLeast(0)
    }

    data class PingSample(val atMs: Long, val ms: Long)

    data class State(
        val startMs: Long = 0L,
        val breaks: List<Break> = emptyList(),
        val baseDownMb: Double = 0.0,
        val baseUpMb: Double = 0.0,
        val pingMin: Long = 0L,
        val pingMax: Long = 0L,
        val pingSum: Long = 0L,
        val pingCount: Long = 0L,
        val pings: List<PingSample> = emptyList(),
    ) {
        val active: Boolean get() = startMs > 0
        val pingAvg: Long get() = if (pingCount == 0L) 0L else pingSum / pingCount
        val openBreak: Break? get() = breaks.lastOrNull()?.takeIf { it.endMs == 0L }
        fun breaksMs(nowMs: Long): Long = breaks.sumOf { it.durationMs(nowMs) }
    }

    /** Перерыв дольше — это уже новый сеанс (подключились заново спустя время). */
    const val NEW_SESSION_GAP_MS = 30 * 60_000L
    /** Сколько хранить замеры пинга для графика. */
    const val PING_WINDOW_MS = 5 * 60_000L
    private const val MAX_BREAKS = 50

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Трафик текущего запуска Go-клиента (его счётчики начинаются с нуля). */
    @Volatile private var runDownMb = 0.0
    @Volatile private var runUpMb = 0.0

    /** Туннель снова работает. Возвращает начало сеанса. */
    @Synchronized
    fun onRunning(nowMs: Long): Long {
        val s = _state.value
        val open = s.openBreak
        if (!s.active || (open != null && nowMs - open.startMs > NEW_SESSION_GAP_MS)) {
            _state.value = State(startMs = nowMs)
            runDownMb = 0.0; runUpMb = 0.0
            return nowMs
        }
        return s.startMs
    }

    /** Поток к серверу готов: перерыв, если был, закончился. */
    @Synchronized
    fun onReady(nowMs: Long) {
        val s = _state.value
        val open = s.openBreak ?: return
        _state.value = s.copy(breaks = s.breaks.dropLast(1) + open.copy(endMs = nowMs))
    }

    /** Туннель перестал работать внутри сеанса: перерыв, трафик запуска — в базу. */
    @Synchronized
    fun onDown(nowMs: Long, reason: String) {
        val s = _state.value
        if (!s.active) return
        val folded = s.copy(baseDownMb = s.baseDownMb + runDownMb, baseUpMb = s.baseUpMb + runUpMb)
        runDownMb = 0.0; runUpMb = 0.0
        _state.value = if (folded.openBreak != null) folded
        else folded.copy(breaks = (folded.breaks + Break(nowMs, 0L, reason.take(80))).takeLast(MAX_BREAKS))
    }

    /** Свежая статистика Go-клиента (трафик запуска, пинг). */
    @Synchronized
    fun onStats(nowMs: Long, downMb: Double?, upMb: Double?, pingMs: Long) {
        if (downMb != null) runDownMb = downMb
        if (upMb != null) runUpMb = upMb
        val s = _state.value
        if (!s.active || pingMs <= 0) return
        val pings = (s.pings + PingSample(nowMs, pingMs)).dropWhile { nowMs - it.atMs > PING_WINDOW_MS }
        _state.value = s.copy(
            pingMin = if (s.pingCount == 0L) pingMs else minOf(s.pingMin, pingMs),
            pingMax = maxOf(s.pingMax, pingMs),
            pingSum = s.pingSum + pingMs,
            pingCount = s.pingCount + 1,
            pings = pings,
        )
    }

    /** Трафик сеанса: прошлые запуски плюс текущий. */
    fun downMb(): Double = _state.value.baseDownMb + runDownMb
    fun upMb(): Double = _state.value.baseUpMb + runUpMb

    /** Пользователь отключился: сеанс закончен. */
    @Synchronized
    fun end() {
        _state.value = State()
        runDownMb = 0.0; runUpMb = 0.0
    }

    /** Остановка по воле пользователя (кнопка, плитка, виджет…) заканчивает сеанс. */
    fun isUserStop(reason: String?): Boolean {
        val r = reason?.lowercase() ?: return false
        return USER_STOPS.any { it in r }
    }

    private val USER_STOPS = listOf("кнопка", "плитка", "виджет", "ярлык", "пользовател", "уведомлени")
}
