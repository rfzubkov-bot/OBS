package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSummaryTest {
    @Test fun duration() {
        assertEquals("42 с", SessionSummary.duration(42_000))
        assertEquals("5 мин", SessionSummary.duration(5 * 60_000L + 3_000))
        assertEquals("2 ч 7 мин", SessionSummary.duration((127) * 60_000L))
    }

    @Test fun bytes() {
        assertEquals("512 КБ", SessionSummary.bytes(512L * 1024))
        assertEquals("1.5 МБ", SessionSummary.bytes(3L * 512 * 1024))
        assertEquals("2.00 ГБ", SessionSummary.bytes(2L shl 30))
    }

    @Test fun line() {
        val l = SessionSummary.line(3_600_000, 10L shl 20, 1L shl 20, "плитка в шторке")
        assertTrue(l, l.startsWith("[ИТОГ] Сессия 1 ч 0 мин"))
        assertTrue(l, l.endsWith("плитка в шторке"))
        assertTrue(SessionSummary.line(1000, 0, 0, null).endsWith("причина не указана"))
    }
}
