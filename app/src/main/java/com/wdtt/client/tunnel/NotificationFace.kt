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
    const val NAME_MAX = 20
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
            // 2.2.14: без «Активных: N» — только трафик и пинг.
            State.CONNECTED -> dropActive(text).ifEmpty { "Туннель активен" }
            State.CONNECTING ->
                if (t.isEmpty() || t == "Подключение") "Подключается…" else "Подключается: ${t.replaceFirstChar { it.lowercase() }}"
            State.RESTORING -> "Восстанавливаем связь…"
            State.WAITING -> "Ждём сеть…"
            State.PAUSED -> text.trim()
        }
    }

    /** Убрать «Активных: N |» из строки статистики. */
    fun dropActive(text: String): String =
        text.replace(Regex("""Активных:\s*\d+\s*\|?\s*"""), "").trim().trim('|').trim()

    /** Имя профиля, укороченное, чтобы система не обрезала имя приложения. */
    fun shortName(name: String): String {
        val n = name.trim()
        return if (n.length <= NAME_MAX) n else n.take(NAME_MAX).trimEnd() + "…"
    }

    /** Как идёт трафик: «Напрямую через сервер», «Через VK Teams», «Через VK», «Через MAX». При белых списках прямой путь закрыт. */
    fun route(whitelist: Boolean?, direct: Boolean, via: String): String = when {
        // 2.2.70: WARP и ключи VLESS/Trojan/SS не используют канал входа — идут прямо к своему серверу.
        via == VIA_WARP -> "WARP напрямую к Cloudflare"
        via == VIA_KEY -> "Напрямую по ключу"
        direct && whitelist != true -> "Напрямую через сервер"
        else -> "Через $via"
    }
    const val VIA_WARP = "WARP"
    const val VIA_KEY = "ключ"

    /**
     * 2.2.15: первая строка (заголовок) — белые списки: «Работают БС» / «Нет БС»
     * (строка над заголовком на части прошивок не видна). Пока не проверяли — путь трафика.
     */
    const val WL_ON = "Работают белые списки"
    const val WL_OFF = "Нет белых списков"
    /** 2.2.17: оранжевый для «Работают белые списки». */
    const val WL_ON_COLOR = 0xFFFF8C00.toInt()

    fun title(whitelist: Boolean?, direct: Boolean, via: String, winter: Boolean = false): String {
        val head = when (whitelist) {
            true -> WL_ON
            false -> WL_OFF
            null -> route(whitelist, direct, via)
        }
        return if (winter) "$head ❄" else head
    }

    /** Текст под заголовком: сначала путь трафика (если его нет в заголовке), затем [body]. */
    fun text(whitelist: Boolean?, direct: Boolean, via: String, body: String, separator: String = " · "): String =
        if (whitelist == null) body else route(whitelist, direct, via) + separator + body

    /** Следующий профиль по кругу для кнопки «Сменить профиль»; null — сменить не на что. */
    fun nextProfile(ids: List<String>, current: String): String? {
        if (ids.size < 2) return null
        val i = ids.indexOf(current)
        return ids[(i + 1).mod(ids.size)]
    }

    /**
     * Обновить ли уведомление сейчас: смена состояния или заголовка — сразу,
     * а только цифры подключённого состояния — не чаще [STATS_MIN_INTERVAL_MS].
     */
    fun shouldPost(
        prevTitle: String?, prevText: String?, prevState: State?, prevAtMs: Long,
        title: String, text: String, state: State, nowMs: Long,
        screenOn: Boolean = true,
    ): Boolean {
        if (title == prevTitle && text == prevText && state == prevState) return false
        // 2.2.16: экран выключен — цифры трафика никто не видит, обновляем только смену состояния.
        if (!screenOn && title == prevTitle && state == prevState) return false
        if (title != prevTitle || state != State.CONNECTED || prevState != State.CONNECTED) return true
        return nowMs - prevAtMs >= STATS_MIN_INTERVAL_MS
    }
}
