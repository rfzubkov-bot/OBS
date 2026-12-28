package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

class DailyReportTest {
    private val now = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US).parse("2026/12/24 22:00:00")!!

    @Test
    fun masksAddressesLinksAndKeys() {
        val line = DailyReport.mask(
            "ОШИБКА 10.1.2.3:56003 my.example.ru:80 https://vk.com/call/join/abc vk.com/call/join/def " +
                "password=qwerty AbCdEf1234567890AbCdEf java.net.SocketTimeoutException",
        )
        listOf("10.1.2.3", "example", "join", "qwerty", "AbCdEf1234567890").forEach {
            assertTrue("$it в $line", !line.contains(it))
        }
        assertTrue(line.contains("java.net.SocketTimeoutException"))
        assertEquals("2026/12/24 21:56:31.123 ОБРЫВ 2.2.40", DailyReport.mask("2026/12/24 21:56:31.123 ОБРЫВ 2.2.40"))
    }

    @Test
    fun takesOnlyErrorsOfTheLastDay() {
        val log = "2026/12/22 10:00:00.000 ОБРЫВ старый\n" +
            "2026/12/24 10:00:00.000 всё хорошо\n" +
            "2026/12/24 11:00:00.000 ОБРЫВ новый"
        assertEquals(listOf("2026/12/24 11:00:00.000 ОБРЫВ новый"), DailyReport.errors(log, now))
        assertTrue(DailyReport.errors("2026/12/24 10:00:00.000 всё хорошо", now).isEmpty())
        fun smooth(slow: Int) = DailyReport.errors("2026/12/24 10:00:00.000 [ПЛАВНОСТЬ] За 5 мин: ответов 9, дольше 1 с: 4, дольше 3 с: $slow, без ответа: 0, самый долгий 2.0 с", now).size
        assertEquals(0, smooth(0))
        assertEquals(1, smooth(2))
        val line = "[ПЛАВНОСТЬ] За 5 мин: ответов 9, дольше 1 с: 4, дольше 3 с: 1, без ответа: 0, самый долгий 3.5 с" +
            " | повторы: к серверу 2 из 50, от сервера 3 из 70 | не поместилось в очередь: к серверу 0, от сервера 1"
        val line62 = line.replace(" | не пом", " | от сервера не по порядку 5, копий 6 | не пом")
        assertEquals(
            "Плавность за сутки: ответов 18, дольше 1 с: 8, дольше 3 с: 2, без ответа: 0" +
                " · повторы: к серверу 4 из 100, от сервера 6 из 140 · от сервера не по порядку 5, копий 6 · не поместилось в очередь: к серверу 0, от сервера 2 · событий сети 12",
            DailyReport.smoothDay("2026/12/24 10:00:00.000 $line\n2026/12/24 10:05:00.000 $line62\n2026/12/24 10:06:00.000 [ЭНЕРГИЯ] событий сети 12, потоков 4", now),
        )
        assertEquals("Плавность за сутки: нет данных · событий сети 0", DailyReport.smoothDay("", now))
    }

    @Test
    fun keepsWhitelistsAndTheReaction() {
        val log = "2026/12/24 11:00:00.000 [СЕТЬ] Оператор включил белые списки: открыт только VK\n" +
            "2026/12/24 11:00:01.000 [МАРШРУТ] Через VK (9 потоков): прямой путь до сервера не отвечает\n" +
            "2026/12/24 12:00:00.000 [СЕТЬ] Белые списки сняты: интернет снова открыт\n" +
            "2026/12/24 12:00:09.000 [МАРШРУТ] Напрямую до сервера (4 потоков)"
        assertEquals(log, DailyReport.errors(log, now).joinToString("\n"))
    }

    @Test
    fun collapsesRepeatsAndKeepsMarkers() {
        val log = "2026/12/24 11:00:00.000 ОБРЫВ новый\n" +
            "===== 11:00:01.000 клиент завершился, код 1 =====\n" +
            "2026/12/24 11:00:02.000 [ВОРКЕР #2] Ошибка (попытка 2): сервер не ответил за 5 с\n" +
            "2026/12/24 11:00:03.000 [ВОРКЕР #14] Ошибка (попытка 3): сервер не ответил за 5 с\n" +
            "2026/12/24 11:01:03.000 [ВОРКЕР #14] Ошибка (попытка 4): сервер не ответил за 5 с"
        val got = DailyReport.collapse(DailyReport.since(log.lineSequence(), "2026/12/24 00:00:00").toList())
        assertEquals(4, got.size)
        assertTrue(got[1].startsWith("====="))
        assertTrue(got[2].endsWith("5 с ×2"))
    }

    @Test
    fun summaryComesFirstAndSizeIsLimited() {
        val day = UptimeMarks.window(listOf(UptimeMark(0, Uptime.Works), UptimeMark(3_600_000, Uptime.Off)), 0, 7_200_000, 7_200_000)
        val summary = DailyReport.summary(day, 3, "Авто", restricted = true, crashed = false)
        val text = DailyReport.build(summary, "", "x".repeat(200_000), List(5_000) { "y".repeat(100) })
        assertTrue(text, text.startsWith("[СВОДКА] сбоев связи: 3 · VPN работал 1 ч 0 мин"))
        assertTrue("${text.length}", text.length <= DailyReport.LIMIT)
    }

    @Test
    fun incidentsKeepTheirContextAndRules() {
        val lines = listOf("2026/12/22 10:00:00 [СБОЙ СВЯЗИ] старый", "    a", "2026/12/24 10:00:00 [СБОЙ СВЯЗИ] новый", "    b")
        assertEquals("2026/12/24 10:00:00 [СБОЙ СВЯЗИ] новый\n    b", Incidents.since(lines, "2026/12/23 22:00:00"))
        assertEquals("", Incidents.since(lines, "2026/12/25 00:00:00"))
        assertTrue(!Incidents.counts(drop = false, works = true, ms = 20_000))
        assertTrue(Incidents.counts(drop = false, works = false, ms = 20_000))
        assertTrue(Incidents.counts(drop = true, works = true, ms = 20_000))
        assertTrue(!Incidents.counts(drop = true, works = true, ms = 10_000))
    }

    @Test
    fun reportAfterIncidentIsNotTooOften() {
        assertEquals(3 * 60_000L, DailyReportWorker.waitMs(now = 100 * 60_000L, sent = 0))
        assertEquals(25 * 60_000L, DailyReportWorker.waitMs(now = 100 * 60_000L, sent = 95 * 60_000L))
    }

    @Test
    fun memoryForTheDay() {
        val now = java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", java.util.Locale.US).parse("2026/12/24 12:00")!!
        val log = "2026/12/24 10:00:00.0 [ЭНЕРГИЯ] a; память: приложение 100 МБ (Java 20, native 30), клиент 40 МБ; нити\n" +
            "2026/12/24 10:05:00.0 [ЭНЕРГИЯ] b; память: приложение 200 МБ (Java 90, native 60), клиент 20 МБ"
        assertEquals(
            "Память за сутки: приложение 150 МБ, пик 200 (Java 90, native 60) · клиент 30 МБ, пик 40",
            DailyReport.memoryDay(log, now),
        )
        assertEquals("Память за сутки: нет данных", DailyReport.memoryDay("", now))
        assertEquals(2048L, EnergyStats.rssKb("Name:\tx\nVmRSS:\t    2048 kB\n"))
    }
}
