package com.wdtt.client.lite

/**
 * Скорость туннеля для виджета (2.1.8): раз в ~2 с сервис туннеля передаёт сюда
 * счётчики байт приложения (клиент OBS работает в том же uid и исключён из VPN,
 * так что его трафик — это трафик туннеля). Хранится последние [SIZE] точек —
 * около полутора минут — для графика.
 */
object TrafficMeter {
    const val SIZE = 45

    private val down = LongArray(SIZE)
    private val up = LongArray(SIZE)
    private var count = 0
    private var head = 0 // куда пишется следующая точка
    private var lastRx = -1L
    private var lastTx = -1L
    private var lastAtMs = 0L

    @Volatile var downBps = 0L
        private set
    @Volatile var upBps = 0L
        private set

    @Synchronized
    fun sample(rxBytes: Long, txBytes: Long, nowMs: Long) {
        if (lastRx < 0 || rxBytes < lastRx || txBytes < lastTx || nowMs <= lastAtMs) {
            lastRx = rxBytes; lastTx = txBytes; lastAtMs = nowMs
            return
        }
        val dt = nowMs - lastAtMs
        // Долгая пауза (телефон спал) — не точка графика, просто новая отправная.
        if (dt > 30_000L) {
            lastRx = rxBytes; lastTx = txBytes; lastAtMs = nowMs
            return
        }
        val d = (rxBytes - lastRx) * 1000L / dt
        val u = (txBytes - lastTx) * 1000L / dt
        lastRx = rxBytes; lastTx = txBytes; lastAtMs = nowMs
        downBps = d; upBps = u
        down[head] = d; up[head] = u
        head = (head + 1) % SIZE
        if (count < SIZE) count++
    }

    @Synchronized
    fun reset() {
        count = 0; head = 0; lastRx = -1L; lastTx = -1L; lastAtMs = 0L
        downBps = 0L; upBps = 0L
    }

    /** Точки от старых к новым. */
    @Synchronized
    fun history(): Pair<LongArray, LongArray> {
        val d = LongArray(count); val u = LongArray(count)
        val start = (head - count + SIZE) % SIZE
        for (i in 0 until count) {
            d[i] = down[(start + i) % SIZE]; u[i] = up[(start + i) % SIZE]
        }
        return d to u
    }

    /** «1,2 МБ/с», «840 КБ/с», «0 КБ/с». */
    fun format(bps: Long): String = when {
        bps >= 1_000_000L -> String.format(java.util.Locale.ROOT, "%.1f МБ/с", bps / 1_000_000.0).replace('.', ',')
        else -> "${bps / 1000} КБ/с"
    }
}
