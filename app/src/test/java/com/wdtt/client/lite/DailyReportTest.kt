package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertEquals("2026/12/24 11:00:00.000 ОБРЫВ новый", DailyReport.build(log, now))
        assertNull(DailyReport.build("2026/12/24 10:00:00.000 всё хорошо", now))
    }

    @Test
    fun keepsWhitelistsAndTheReaction() {
        val log = "2026/12/24 11:00:00.000 [СЕТЬ] Оператор включил белые списки: открыт только VK\n" +
            "2026/12/24 11:00:01.000 [МАРШРУТ] Через VK (9 потоков): прямой путь до сервера не отвечает\n" +
            "2026/12/24 12:00:00.000 [СЕТЬ] Белые списки сняты: интернет снова открыт\n" +
            "2026/12/24 12:00:09.000 [МАРШРУТ] Напрямую до сервера (4 потоков)"
        assertEquals(log, DailyReport.build(log, now))
    }
}
