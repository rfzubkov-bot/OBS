package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class TopThreadsTest {
    @Test fun sumsByNameAndSortsByCpu() {
        val before = mapOf(1 to ("main" to 10L), 2 to ("worker" to 5L))
        val after = mapOf(1 to ("main" to 30L), 2 to ("worker" to 105L), 3 to ("worker" to 50L), 4 to ("idle" to 0L))
        assertEquals("worker 1500 мс, main 200 мс", EnergyStats.topThreads(before, after, 100L))
    }
}
