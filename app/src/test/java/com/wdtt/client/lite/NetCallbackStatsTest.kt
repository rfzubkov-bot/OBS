package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetCallbackStatsTest {
    @Test
    fun countsSubscriptionsAndEvents() {
        NetCallbackStats.registered("t1")
        NetCallbackStats.event("t1"); NetCallbackStats.event("t1")
        val line = NetCallbackStats.line()
        assertTrue(line, "t1 1" in line && "t1 2" in line)
        NetCallbackStats.unregistered("t1")
        assertFalse(NetCallbackStats.line().contains("t1"))
    }

    @Test
    fun watchdogFiresAfterThreeBusyPointsOncePerHour() {
        var calls = 0
        NetCallbackStats.resubscribe = { calls++ }
        val t0 = 10_000_000_000L
        assertFalse(NetCallbackStats.check(false, 12.0, 0, "x", t0))
        assertFalse(NetCallbackStats.check(false, 12.0, 0, "x", t0 + 1))
        assertTrue(NetCallbackStats.check(false, 12.0, 0, "x", t0 + 2))
        repeat(3) { assertFalse(NetCallbackStats.check(false, 12.0, 0, "x", t0 + 10 + it)) }
        // Экран включён или есть трафик — не считается.
        repeat(3) { assertFalse(NetCallbackStats.check(true, 50.0, 0, "x", t0 + 2 * 3600_000L + it)) }
        assertEquals(1, calls)
        NetCallbackStats.resubscribe = null
    }
}
