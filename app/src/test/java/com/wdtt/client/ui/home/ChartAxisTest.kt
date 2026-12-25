package com.wdtt.client.ui.home

import com.wdtt.client.lite.Uptime
import com.wdtt.client.lite.UptimeDay
import com.wdtt.client.lite.UptimeSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartAxisTest {
    @Test fun ticksAreRound() {
        assertEquals(listOf(0f, 20f, 40f), axisTicks(0f..50f))
        assertEquals(listOf(-120f, -100f, -80f), axisTicks(-125f..-65f))
        assertEquals(emptyList<Float>(), axisTicks(0f..0f))
        for (top in listOf(1f, 3f, 7.3f, 45f, 95f, 420f)) assertTrue("$top", axisTicks(0f..top).size in 2..5)
    }

    @Test fun oneDropIsNeverHundredPercent() {
        val day = UptimeDay(0, 86_400_000, listOf(UptimeSpan(0, 80_000_000, Uptime.Works), UptimeSpan(80_000_000, 80_020_000, Uptime.Down)), 1)
        assertEquals(99, steadyPercent(listOf(day)))
        assertNull(steadyPercent(listOf(UptimeDay(0, 86_400_000, emptyList(), 0))))
        assertEquals("1 ч", hoursText(3_600_000))
        assertEquals("59 мин", hoursText(3_599_000))
    }
}
