package com.wdtt.client.lite

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 2.2.69: подписки на сетевые события и сколько событий пришло от каждой — для строки
 * [ЭНЕРГИЯ]. Ночь 29.12 (vivo, 2.2.62): экран выключен, трафика нет, а приложение 7 часов
 * держало 10–15% CPU, системный ConnectivityThread — 4–8 с за 5 минут. Виновника по журналу
 * было не найти.
 *
 * Сторож: приложение больше 15 минут грузит CPU при выключенном экране без трафика —
 * журнал и пересоздание подписок службы ([resubscribe] задаёт TunnelService).
 */
object NetCallbackStats {
    private val active = ConcurrentHashMap<String, AtomicInteger>()
    private val events = ConcurrentHashMap<String, AtomicLong>()

    /** Пересоздать подписки службы туннеля; null — службы нет. */
    @Volatile var resubscribe: (() -> Unit)? = null

    fun registered(source: String) { active.getOrPut(source) { AtomicInteger() }.incrementAndGet() }

    fun unregistered(source: String) { active[source]?.let { if (it.get() > 0) it.decrementAndGet() } }

    fun event(source: String) { events.getOrPut(source) { AtomicLong() }.incrementAndGet() }

    /** «; сеть: подписки main 1, trusted 1; события за 5 мин main 12» — события обнуляются. */
    fun line(): String {
        val subs = active.entries.filter { it.value.get() > 0 }.sortedBy { it.key }
            .joinToString(", ") { "${it.key} ${it.value.get()}" }
        val ev = events.entries.map { it.key to it.value.getAndSet(0) }.filter { it.second > 0 }
            .sortedByDescending { it.second }.joinToString(", ") { "${it.first} ${it.second}" }
        if (subs.isEmpty() && ev.isEmpty()) return ""
        return "; сеть: подписки ${subs.ifEmpty { "нет" }}; события ${ev.ifEmpty { "нет" }}"
    }

    private const val STORM_CPU_PCT = 5.0
    private const val STORM_BYTES = 2L * 1024 * 1024
    private const val STORM_POINTS = 3 // точки по 5 минут
    private const val STORM_REPEAT_MS = 60 * 60_000L

    private var strikes = 0
    private var lastActionMs = 0L

    /**
     * Точка энергопотребления; true — сработал сторож (журнал и пересоздание подписок).
     * [nowMs] — для тестов.
     */
    @Synchronized
    fun check(screenOn: Boolean, appCpuPct: Double, bytes: Long, threads: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        strikes = if (!screenOn && bytes < STORM_BYTES && appCpuPct > STORM_CPU_PCT) strikes + 1 else 0
        if (strikes < STORM_POINTS || nowMs - lastActionMs < STORM_REPEAT_MS) return false
        lastActionMs = nowMs
        strikes = 0
        RawLog.add(
            "[СТОРОЖ CPU] Экран выключен, трафика нет, а приложение 15 мин грузит CPU " +
                "(${"%.1f".format(java.util.Locale.US, appCpuPct)}%) — пересоздаю подписки на сеть. Нити: ${threads.ifEmpty { "?" }}",
        )
        runCatching { resubscribe?.invoke() }
        return true
    }
}
