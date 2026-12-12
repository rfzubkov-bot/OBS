package com.wdtt.client.lite

import android.net.TrafficStats
import android.os.Process

/**
 * Итог сессии при отключении (2.2.1, идея из WDTT-Plus v4): длительность, трафик
 * туннеля и причина — одной строкой в журнале. Трафик — байты процесса OBS
 * (приложение и клиент) с начала сессии, т. е. то, что прошло через VK.
 */
object SessionSummary {
    @Volatile private var startedMs = 0L
    @Volatile private var rx0 = 0L
    @Volatile private var tx0 = 0L

    fun begin(nowMs: Long = System.currentTimeMillis()) {
        startedMs = nowMs
        rx0 = uidRx()
        tx0 = uidTx()
    }

    fun end(reason: String?, nowMs: Long = System.currentTimeMillis()) {
        val started = startedMs
        if (started == 0L) return
        startedMs = 0L
        val rx = (uidRx() - rx0).coerceAtLeast(0L)
        val tx = (uidTx() - tx0).coerceAtLeast(0L)
        RawLog.add(line(nowMs - started, rx, tx, reason))
    }

    fun line(durationMs: Long, rxBytes: Long, txBytes: Long, reason: String?): String {
        val why = reason?.takeIf { it.isNotBlank() } ?: "причина не указана"
        return "[ИТОГ] Сессия ${duration(durationMs)} · ↓${bytes(rxBytes)} ↑${bytes(txBytes)} · $why"
    }

    fun duration(ms: Long): String {
        val totalMin = (ms / 60_000L).coerceAtLeast(0L)
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            ms < 60_000L -> "${(ms / 1000L).coerceAtLeast(0L)} с"
            h == 0L -> "$m мин"
            else -> "$h ч $m мин"
        }
    }

    fun bytes(b: Long): String = when {
        b >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f ГБ", b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f МБ", b / (1L shl 20).toDouble())
        else -> "${b / 1024} КБ"
    }

    private fun uidRx() = runCatching { TrafficStats.getUidRxBytes(Process.myUid()) }.getOrDefault(0L).coerceAtLeast(0L)
    private fun uidTx() = runCatching { TrafficStats.getUidTxBytes(Process.myUid()) }.getOrDefault(0L).coerceAtLeast(0L)
}
