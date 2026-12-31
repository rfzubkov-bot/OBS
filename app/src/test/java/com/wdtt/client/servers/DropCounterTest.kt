package com.wdtt.client.servers

import org.junit.Assert.assertEquals
import org.junit.Test

class DropCounterTest {
    @Test fun afterReset() {
        assertEquals(3 to 5, DropCounter.since(current = 8, base = 5, ageMs = 1000))
        assertEquals(0 to 2, DropCounter.since(current = 2, base = 5, ageMs = 1000))
        assertEquals(4 to 0, DropCounter.since(current = 4, base = 5, ageMs = 25 * 3600_000L))
    }
}
