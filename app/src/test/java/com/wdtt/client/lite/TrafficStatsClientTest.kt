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
}
