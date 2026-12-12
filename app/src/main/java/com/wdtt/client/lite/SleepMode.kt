package com.wdtt.client.lite

/**
 * Режим при выключенном экране (2.2.1, идея из WDTT-Plus v18).
 *
 * - «Удержание»: клиент не переходит на редкие keepalive, потоки не засыпают,
 *   телефон не отпускается спать — соединение держится лучше всего, батарея тратится сильнее.
 * - «Баланс» (как было): редкие keepalive, через 5 мин простоя остаются 9 потоков.
 * - «Экономия»: то же, но 9 потоков уже через 2 мин, и в простое телефону
 *   разрешено засыпать (прежний переключатель «Экономия батареи»).
 */
object SleepMode {
    const val HOLD = "hold"
    const val BALANCED = "balanced"
    const val SAVING = "saving"

    fun normalize(mode: String?): String = when (mode?.trim()?.lowercase()) {
        HOLD -> HOLD
        SAVING -> SAVING
        else -> BALANCED
    }

    fun title(mode: String): String = when (normalize(mode)) {
        HOLD -> "удержание"
        SAVING -> "экономия"
        else -> "баланс"
    }

    /** Клиенту сообщать о выключенном экране (реже keepalive). */
    fun lowPowerKeepalive(mode: String) = normalize(mode) != HOLD

    /** Через сколько после выключения экрана усыплять лишние потоки; null — никогда. */
    fun idleAfterMs(mode: String): Long? = when (normalize(mode)) {
        HOLD -> null
        SAVING -> 2 * 60_000L
        else -> 5 * 60_000L
    }
}
