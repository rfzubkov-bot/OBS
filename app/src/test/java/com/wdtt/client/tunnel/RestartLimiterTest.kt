package com.wdtt.client.tunnel

import org.junit.Assert.assertEquals
import org.junit.Test

class RestartLimiterTest {
    @Test fun gapThenWindow() {
        val l = RestartLimiter()
        assertEquals(0L, l.waitMs(0))
        l.note(0)
        assertEquals(15_000L, l.waitMs(5_000))
        for (t in 1..4) l.note(t * 20_000L)
        assertEquals(200_000L, l.waitMs(100_000))
        assertEquals(0L, l.waitMs(300_000))
    }
}
