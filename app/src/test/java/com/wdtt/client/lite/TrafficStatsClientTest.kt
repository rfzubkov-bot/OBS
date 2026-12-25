package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficStatsClientTest {
    @Test
    fun monthTitle() {
        assertEquals("Декабрь 2026", TrafficStatsClient.monthTitle("2026-12"))
        assertEquals("Январь 2027", TrafficStatsClient.monthTitle("2027-01"))
        assertEquals("bad", TrafficStatsClient.monthTitle("bad"))
    }

    @Test
    fun percentAndGb() {
        assertEquals(0, TrafficStatsClient.percent(5, 0))
        assertEquals(67, TrafficStatsClient.percent(2, 3))
        assertEquals("1,5 ГБ", TrafficStatsClient.gb(1610612736L))
    }

    @Test
    fun smallVolumesInMegabytes() {
        assertEquals("0,0 ГБ", TrafficStatsClient.gb(0))
        assertEquals("1 МБ", TrafficStatsClient.gb(1))
        assertEquals("50 МБ", TrafficStatsClient.gb(50L * 1048576))
        assertEquals("1,0 ГБ", TrafficStatsClient.gb(1073741824L))
    }

    @Test
    fun periodStartTitle() {
        val old = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Moscow"))
        try {
            assertEquals("", TrafficStatsClient.sinceTitle(0))
            // 1 декабря 2026, 00:00 МСК — без времени.
            assertEquals("с 1 декабря", TrafficStatsClient.sinceTitle(1796072400L))
            // 5 декабря 2026, 14:20 МСК — со временем.
            assertEquals("с 5 декабря, 14:20", TrafficStatsClient.sinceTitle(1796072400L + 4 * 86400 + 14 * 3600 + 20 * 60))
        } finally {
            java.util.TimeZone.setDefault(old)
        }
    }
}
