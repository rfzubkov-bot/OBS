package com.wdtt.client

/**
 * 2.2.71: потоки по транспорту и потери к серверу — хвост строки [СТАТИСТИКА]
 * («… | TCP: 9 | UDP: 7 | Потери: 0.4%»). У клиента старше 2.2.71 хвоста нет: [known]=false.
 */
data class StreamInfo(val tcp: Int = 0, val udp: Int = 0, val lossPct: Double? = null, val known: Boolean = false, val direct: Int = 0, val split: Int? = null) {
    companion object {
        private val tcpRe = Regex("""TCP:\s*(\d+)""")
        private val udpRe = Regex("""UDP:\s*(\d+)""")
        private val directRe = Regex("""Прямых:\s*(\d+)""")
        private val splitRe = Regex("""Дробление:\s*(\d+)""")
        private val lossRe = Regex("""Потери:\s*([\d.,]+)%""")

        fun parse(line: String): StreamInfo {
            val tcp = tcpRe.find(line)?.groupValues?.get(1)?.toIntOrNull()
            val udp = udpRe.find(line)?.groupValues?.get(1)?.toIntOrNull()
            val loss = lossRe.find(line)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
            val direct = directRe.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            return StreamInfo(tcp ?: 0, udp ?: 0, loss, known = tcp != null || udp != null, direct = direct,
                split = splitRe.find(line)?.groupValues?.get(1)?.toIntOrNull())
        }
    }
}

/** Замер пинга: когда (мс с 1970) и сколько. */
data class PingPoint(val at: Long, val ms: Long)

/** 2.2.71: последние замеры пинга для графика на главной (до [MAX] точек, новые в конце). */
object PingHistory {
    const val MAX = 120
    val points = kotlinx.coroutines.flow.MutableStateFlow<List<PingPoint>>(emptyList())

    fun add(ms: Long, at: Long = System.currentTimeMillis()) {
        if (ms <= 0) return
        points.value = (points.value + PingPoint(at, ms)).takeLast(MAX)
    }

    fun clear() { points.value = emptyList() }
}
