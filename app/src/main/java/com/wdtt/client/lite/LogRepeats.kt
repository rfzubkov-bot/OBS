package com.wdtt.client.lite

/**
 * Движок сторонних ключей пишет одну и ту же ошибку сотнями строк за минуту и вытесняет
 * из журнала всё остальное. Первая строка остаётся, повторы за [windowMs] считаются.
 */
internal class LogRepeats(private val windowMs: Long = 10_000) {
    private class Seen(val since: Long, val text: String, var more: Int = 0)

    private val seen = LinkedHashMap<String, Seen>()
    private val engine = Regex("""\[(Error|Warning)]""")
    private val digits = Regex("""\d+""")

    /** Что записать вместо [line]: саму строку, итоги прошедших повторов или ничего. */
    fun accept(line: String, now: Long): List<String> {
        val out = mutableListOf<String>()
        val it = seen.values.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (now - s.since < windowMs) continue
            if (s.more > 0) out.add("[ЖУРНАЛ] Ещё ${s.more} раз: ${s.text}")
            it.remove()
        }
        val tag = engine.find(line) ?: return out.apply { add(line) }
        val text = line.substring(tag.range.first)
        val key = text.replace(digits, "N")
        val known = seen[key]
        if (known != null) known.more++ else {
            seen[key] = Seen(now, text)
            out.add(line)
        }
        return out
    }
}
