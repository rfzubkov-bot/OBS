package com.wdtt.client

/**
 * Лицо уведомления о подключении (2.2.11, по образцу qWDTT 1.4.3): состояние простыми
 * словами, свой значок для каждого, заголовок — имя профиля или «Белые списки».
 * Здесь только решения без Android — их проверяют юнит-тесты.
 */
object NotificationFace {

    enum class State { CONNECTING, CONNECTED, RESTORING, WAITING, PAUSED }

    /** Цифры подключённого состояния — не чаще раза в столько. */
    const val STATS_MIN_INTERVAL_MS = 5_000L
    const val NAME_MAX = 12
    /** Оранжевый — белые списки. */
    const val WHITELIST_COLOR = 0xFFFF8A00.toInt()

    /** Состояние по строке, которую служба кладёт в уведомление. */
    fun state(text: String, connecting: Boolean): State {
        val t = text.trim()
        return when {
            t.startsWith("Пауза") -> State.PAUSED
            t.startsWith("Ожидание сети") -> State.WAITING
            t.startsWith("Переподключение") || t.startsWith("Восстановление") || t.startsWith("Переключаемся") -> State.RESTORING
            connecting || t.startsWith("Подключение") -> State.CONNECTING
            else -> State.CONNECTED
        }
    }

    /** Что сказать словами о состоянии (и на экране блокировки — только это). */
    fun stateWords(state: State): String = when (state) {
        State.CONNECTING -> "Подключается"
        State.CONNECTED -> "Подключено"
        State.RESTORING -> "Восстанавливаем связь"
        State.WAITING -> "Ждём сеть"
        State.PAUSED -> "Пауза"
    }

    /** Текст под заголовком: у подключения — этап, у подключённого — трафик и пинг. */
    fun body(state: State, text: String): String {
        val t = text.trim().trimEnd('.', '…')
        return when (state) {
            State.CONNECTED -> text.trim().ifEmpty { "Туннель активен" }
            State.CONNECTING ->
                if (t.isEmpty() || t == "Подключение") "Подключается…" else "Подключается: ${t.replaceFirstChar { it.lowercase() }}"
            State.RESTORING -> "Восстанавливаем связь…"
            State.WAITING -> "Ждём сеть…"
            State.PAUSED -> text.trim()
        }
    }

    /** Имя профиля, укороченное, чтобы система не обрезала имя приложения. */
    fun shortName(name: String): String {
        val n = name.trim()
        return if (n.length <= NAME_MAX) n else n.take(NAME_MAX).trimEnd() + "…"
    }

    /** Заголовок: «OBS · Белые списки», иначе «OBS · <профиль>», иначе «OBS». */
    fun title(base: String, profileName: String, whitelist: Boolean): String = when {
        whitelist -> "$base · Белые списки"
        profileName.isNotBlank() -> "$base · ${shortName(profileName)}"
        else -> base
    }

    /**
     * Обновить ли уведомление сейчас: смена состояния или заголовка — сразу,
     * а только цифры подключённого состояния — не чаще [STATS_MIN_INTERVAL_MS].
     */
    fun shouldPost(
        prevTitle: String?, prevText: String?, prevState: State?, prevAtMs: Long,
        title: String, text: String, state: State, nowMs: Long,
    ): Boolean {
        if (title == prevTitle && text == prevText && state == prevState) return false
        if (title != prevTitle || state != State.CONNECTED || prevState != State.CONNECTED) return true
        return nowMs - prevAtMs >= STATS_MIN_INTERVAL_MS
    }
}
