package com.wdtt.client.lite

/** Разбор отчётов телефонов для админа: что случалось за сутки и что с этим делать. */
object ReportDigest {
    data class Cause(val title: String, val count: Int, val advice: String, val kind: Kind = Kind.Other)

    data class Device(val date: String, val version: String, val causes: List<Cause>, val restricted: Boolean, val episodes: List<String> = emptyList())

    private val header = Regex("""^===== (\d{4}-\d\d-\d\d \d\d:\d\d) UTC · ключ «(.*)» · (.*) · (\S+) =====$""")
    private val episode = Regex("""(\d{4}/\d\d/\d\d \d\d:\d\d:\d\d)\S* \[СБОЙ СВЯЗИ]""")
    private val turnSilent = Regex("""all retransmissions failed|TURN TCP: dial tcp.*timeout""")

    fun key(label: String, model: String) = "${label.trim()}|${model.trim()}".lowercase()

    /** Свежий отчёт каждого устройства из ответа `/admin/reports`. */
    fun parse(reports: String): Map<String, Device> {
        val blocks = HashMap<String, Pair<MatchResult, List<String>>>()
        var head: MatchResult? = null
        var body = ArrayList<String>()
        fun flush() {
            val h = head ?: return
            val k = key(h.groupValues[2], h.groupValues[3])
            val old = blocks[k]
            if (old == null || old.first.groupValues[1] < h.groupValues[1]) blocks[k] = h to body
        }
        for (raw in reports.lineSequence()) {
            val line = raw.trimEnd()
            val h = if (line.startsWith("=====")) header.find(line) else null
            if (h != null) {
                flush()
                head = h
                body = ArrayList()
            } else {
                body.add(line)
            }
        }
        flush()
        return blocks.mapValues { (_, v) -> device(v.first, v.second) }
    }

    private fun device(h: MatchResult, lines: List<String>): Device {
        val model = h.groupValues[3]
        val from = lines.indexOfFirst { it.startsWith("--- Сбои связи") }
        val section = if (from < 0) emptyList() else
            lines.subList(from + 1, lines.size).takeWhile { !it.startsWith("--- ") }
        val causes = causes(section, model)
        val restricted = lines.any { it.startsWith("[СВОДКА]") && it.contains("работа в фоне ограничена") }
        val episodes = section.mapNotNull { line ->
            val m = episode.find(line) ?: return@mapNotNull null
            "${m.groupValues[1].substring(11, 16)} ${line.substring(m.range.last + 1).trim()}"
        }.takeLast(5).reversed()
        return Device(h.groupValues[1], h.groupValues[4], causes, restricted, episodes)
    }

    /** Строки журнала сбоев (свои или из отчёта) → причины, частые первыми. */
    fun causes(lines: List<String>, model: String): List<Cause> {
        val episodes = LinkedHashMap<String, StringBuilder>()
        var current: StringBuilder? = null
        for (line in lines) {
            val start = episode.find(line)
            if (start != null) current = episodes.getOrPut(start.groupValues[1]) { StringBuilder() }
            if (line.contains("[СБОЙ ЗАКОНЧИЛСЯ]")) current = null
            current?.appendLine(line)
        }
        return episodes.values.map { classify(it.toString()) }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
            .map { (kind, n) -> Cause(kind.title, n, advice(kind, model), kind) }
    }

    /** Время последнего сбоя («yyyy/MM/dd HH:mm:ss»), пусто — сбоев нет. */
    fun lastStamp(lines: List<String>): String =
        lines.mapNotNull { episode.find(it)?.groupValues?.get(1) }.maxOrNull().orEmpty()

    enum class Kind(val title: String) {
        Weak("VPN сам встал на паузу: слабая сеть 2G"),
        Killed("Телефон выгрузил приложение"),
        NoNetwork("На телефоне пропадала сеть"),
        KeyServer("Не отвечал сервер стороннего ключа"),
        Turn("Не отвечал мобильный интернет"),
        Stall("Связь замирала, потоки переподключались"),
        Connect("Не получилось подключиться"),
        Other("Причина по журналу не ясна"),
    }

    private fun classify(text: String): Kind {
        val killed = text.lineSequence().any {
            it.contains("Android остановил") && !it.contains("приложение обновлено") && !it.contains("пользователем")
        }
        return when {
            text.contains("Слабая сеть (") -> Kind.Weak
            killed -> Kind.Killed
            text.contains("network is unreachable") || text.contains("Сеть пропала") -> Kind.NoNetwork
            text.contains("[PROXY] Сервер ключа") || text.contains("failed to dial") -> Kind.KeyServer
            turnSilent.containsMatchIn(text) -> Kind.Turn
            text.contains("поток не отвечает") || text.contains("Сервер не отвечает") -> Kind.Stall
            text.lineSequence().first().contains("подключение") -> Kind.Connect
            else -> Kind.Other
        }
    }

    private fun advice(kind: Kind, model: String): String = when (kind) {
        Kind.Weak -> "Если нужна связь и на 2G — выключить «Пауза при слабой сети»."
        Kind.Killed -> killedAdvice(model.lowercase())
        Kind.NoNetwork, Kind.Turn -> "Приложением не лечится: покрытие или Wi‑Fi."
        Kind.KeyServer -> "Взять ключи из подписки с переключением по пингу."
        Kind.Stall -> "Обычно слабый сигнал, проходит само."
        Kind.Connect -> "Повторить позже или сменить канал входа."
        Kind.Other -> "Если повторяется — прислать журнал."
    }

    private fun killedAdvice(model: String): String = when {
        "honor" in model || "huawei" in model -> "Настройки → Запуск приложений → ОБС: вручную, все три галочки."
        "vivo" in model -> "Разрешить ОБС работу в фоне при высоком расходе батареи."
        "samsung" in model -> "Убрать ОБС из «спящих приложений»."
        "xiaomi" in model || "redmi" in model || "poco" in model -> "Включить автозапуск и «Без ограничений» в батарее."
        else -> "Снять ограничения батареи для ОБС."
    }
}
