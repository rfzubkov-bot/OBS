package com.wdtt.client.lite

/**
 * Клиент печатает [СТАТИСТИКА] каждые 3 с: приложению это нужно для экрана, а в
 * журнале такие строки занимали 60 % и вытесняли ночь. В журнал идёт строка раз
 * в [EVERY_MS] или сразу, если изменилось число потоков или пропал/появился пинг.
 */
class StatsThinner {
    private var lastKeptAt = 0L
    private var lastKey: String? = null

    fun keep(line: String, nowMs: Long): Boolean {
        if (!line.contains("[СТАТИСТИКА]")) return true
        val key = activeRe.find(line)?.groupValues?.get(1).orEmpty() + "|" + line.contains("Пинг:")
        if (key != lastKey || nowMs - lastKeptAt >= EVERY_MS) {
            lastKey = key
            lastKeptAt = nowMs
            return true
        }
        return false
    }

    companion object {
        const val EVERY_MS = 30_000L
        private val activeRe = Regex("""Активных: (\d+)""")
    }
}
