package com.wdtt.client.lite

/**
 * Возврат «Авто» на основной профиль.
 *
 * Когда «Авто» уходит с профиля, тот запоминается как основной. Пока работает
 * запасной, основной раз в [backoffMs] проверяют напрямую; как только он
 * отвечает — возвращаются. Если основной снова не заработал и «Авто» ушёл с
 * него меньше чем через [STABLE_MS], промежуток удваивается (до [MAX_MS]),
 * чтобы не прыгать туда-обратно. Проработал основной [STABLE_MS] — всё
 * забывается. Выбрал пользователь профиль сам — тоже.
 *
 * Время — настенные миллисекунды: состояние переживает перезапуск процесса.
 */
class HomeReturn(
    var homeId: String? = null,
    var awayId: String? = null,
    var backoffMs: Long = BASE_MS,
    var nextCheckAt: Long = 0L,
    var returnedAt: Long = 0L,
) {
    companion object {
        const val BASE_MS = 5 * 60_000L
        const val MAX_MS = 60 * 60_000L
        const val STABLE_MS = 3 * 60_000L
    }

    /** «Авто» переключает профиль [fromId] → [toId]. */
    fun onAutoSwitch(fromId: String, toId: String, now: Long) {
        val home = homeId
        if (home == null) {
            homeId = fromId
            backoffMs = BASE_MS
        } else if (fromId == home && returnedAt > 0L && now - returnedAt < STABLE_MS) {
            backoffMs = minOf(backoffMs * 2, MAX_MS)
        }
        awayId = toId
        returnedAt = 0L
        nextCheckAt = now + backoffMs
    }

    /** Раз в секунду. true — пора проверить основной профиль. */
    fun tick(currentId: String, now: Long): Boolean {
        val home = homeId ?: return false
        if (currentId == home) {
            if (returnedAt == 0L) returnedAt = now // «Авто» пришёл на основной по кругу
            else if (now - returnedAt >= STABLE_MS) reset()
            return false
        }
        if (currentId != awayId) { reset(); return false } // профиль выбрал пользователь
        return now >= nextCheckAt
    }

    /** Проверка началась: следующая — не раньше чем через [backoffMs]. */
    fun onCheckStarted(now: Long) { nextCheckAt = now + backoffMs }

    /** Основной ответил, возвращаемся. */
    fun onReturn(now: Long) {
        awayId = homeId
        returnedAt = now
    }

    /** Основной профиль удалён — помнить нечего. */
    fun reset() {
        homeId = null
        awayId = null
        backoffMs = BASE_MS
        nextCheckAt = 0L
        returnedAt = 0L
    }
}
