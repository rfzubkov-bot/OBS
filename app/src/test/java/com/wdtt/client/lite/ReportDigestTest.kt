package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class ReportDigestTest {
    private fun report(date: String, vararg body: String) =
        "===== $date UTC · ключ «Мама» · HONOR X9 · 3.0.1 =====\n[СВОДКА] сбоев связи: 2 · работа в фоне ограничена\n--- Сбои связи\n" +
            body.joinToString("\n") + "\n--- Журнал: ошибки за сутки\nнет\n"

    @Test fun newestReportIsGrouped() {
        val text = report("2026-12-29 10:00", "2026/12/29 09:00:00 [СБОЙ СВЯЗИ] обрыв") +
            report(
                "2026-12-30 10:00",
                "2026/12/30 09:00:00 [СБОЙ СВЯЗИ] обрыв",
                "    connect: network is unreachable",
                "2026/12/30 09:10:00 [СБОЙ СВЯЗИ] обрыв",
                "    [СЕТЬ] Сеть пропала (Wi‑Fi)",
                "2026/12/30 09:20:00 [СБОЙ СВЯЗИ] подключение",
                "    [СИСТЕМА] Android остановил OBS (сигнал системы)",
            )
        val d = ReportDigest.parse(text).getValue(ReportDigest.key("Мама", "HONOR X9"))
        assertEquals(listOf(2, 1), d.causes.map { it.count })
        assertEquals("На телефоне пропадала сеть", d.causes[0].title)
        assertEquals(true, d.causes[1].advice.contains("Запуск приложений"))
        assertEquals(true, d.restricted)
        assertEquals("2026-12-30 10:00", d.date)
    }
}
