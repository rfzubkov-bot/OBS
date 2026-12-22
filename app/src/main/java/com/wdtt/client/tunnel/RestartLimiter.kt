package com.wdtt.client.tunnel

/**
 * 2.2.26 (по образцу qWDTT Client 1.5): перезапуски из-за смены сети не чаще
 * одного в 20 с и пяти за 5 минут. Перезапуск не отменяется, а откладывается.
 */
internal class RestartLimiter(
    private val minGapMs: Long = 20_000L,
    private val windowMs: Long = 5 * 60_000L,
    private val maxInWindow: Int = 5,
) {
    private val done = ArrayDeque<Long>()

    /** Сколько ждать перед перезапуском; 0 — можно сейчас. */
    fun waitMs(now: Long): Long {
        while (done.isNotEmpty() && now - done.first() >= windowMs) done.removeFirst()
        val gap = done.lastOrNull()?.let { it + minGapMs - now } ?: 0L
        val window = if (done.size >= maxInWindow) done.first() + windowMs - now else 0L
        return maxOf(gap, window, 0L)
    }

    fun note(now: Long) {
        done.addLast(now)
    }
}
