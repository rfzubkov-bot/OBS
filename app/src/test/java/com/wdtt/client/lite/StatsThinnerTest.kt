package com.wdtt.client.lite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsThinnerTest {
    private fun stats(active: Int, ping: Boolean) =
        "2026/12/09 10:04:01.326547 [СТАТИСТИКА] Активных: $active | Трафик: 8.75 МБ" + (if (ping) " | Пинг: 139 мс" else "")

    @Test fun keepsEveryThirtySecondsAndOnChange() {
        val t = StatsThinner()
        assertTrue(t.keep(stats(18, true), 0))
        assertFalse(t.keep(stats(18, true), 3_000))
        assertFalse(t.keep(stats(18, true), 27_000))
        assertTrue(t.keep(stats(18, true), 30_000))
        assertTrue("число потоков изменилось", t.keep(stats(16, true), 33_000))
        assertTrue("пинг пропал", t.keep(stats(16, false), 36_000))
        assertFalse(t.keep(stats(16, false), 39_000))
    }

    @Test fun otherLinesAlwaysKept() {
        val t = StatsThinner()
        repeat(5) { assertTrue(t.keep("[ПОТОКИ] В работе 18", it * 1000L)) }
    }
}
