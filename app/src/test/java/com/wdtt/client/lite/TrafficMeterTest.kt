package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class TrafficMeterTest {
    @Before fun setUp() = TrafficMeter.reset()

    @Test fun firstSampleOnlySetsBase() {
        TrafficMeter.sample(1000, 500, 1_000)
        assertEquals(0, TrafficMeter.history().first.size)
    }

    @Test fun ratePerSecond() {
        TrafficMeter.sample(0, 0, 0)
        TrafficMeter.sample(2_000_000, 100_000, 2_000)
        assertEquals(1_000_000L, TrafficMeter.downBps)
        assertEquals(50_000L, TrafficMeter.upBps)
    }

    @Test fun longGapSkipped() {
        TrafficMeter.sample(0, 0, 0)
        TrafficMeter.sample(5_000_000, 0, 60_000)
        assertEquals(0, TrafficMeter.history().first.size)
    }

    @Test fun ringKeepsNewest() {
        TrafficMeter.sample(0, 0, 0)
        for (i in 1..(TrafficMeter.SIZE + 5)) TrafficMeter.sample(i * 1000L * i, 0, i * 1000L)
        val (d, _) = TrafficMeter.history()
        assertEquals(TrafficMeter.SIZE, d.size)
        val n = TrafficMeter.SIZE + 5
        assertEquals((n.toLong() * n - (n - 1).toLong() * (n - 1)) * 1000L, d.last())
    }

    @Test fun format() {
        assertEquals("1,5 МБ/с", TrafficMeter.format(1_500_000))
        assertEquals("840 КБ/с", TrafficMeter.format(840_000))
    }
}
