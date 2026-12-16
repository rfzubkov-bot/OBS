package com.wdtt.client.lite

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTrackerTest {
    @After
    fun tearDown() = SessionTracker.end()

    @Test
    fun reconnectInsideSessionKeepsTimeAndTraffic() {
        val t0 = 1_000_000L
        assertEquals(t0, SessionTracker.onRunning(t0))
        SessionTracker.onStats(t0 + 1_000, 10.0, 2.0, 100)
        // Перезапуск потоков: туннель опустился и поднялся.
        SessionTracker.onDown(t0 + 60_000, "смена сети")
        assertEquals(t0, SessionTracker.onRunning(t0 + 62_000))
        SessionTracker.onReady(t0 + 65_000)
        // Новый клиент считает с нуля.
        SessionTracker.onStats(t0 + 70_000, 1.5, 0.5, 120)
        assertEquals(11.5, SessionTracker.downMb(), 1e-9)
        assertEquals(2.5, SessionTracker.upMb(), 1e-9)
        val s = SessionTracker.state.value
        assertEquals(1, s.breaks.size)
        assertEquals(5_000L, s.breaks[0].durationMs(t0 + 100_000))
        assertEquals("смена сети", s.breaks[0].reason)
    }

    @Test
    fun repeatedDownWithoutReadyIsOneBreak() {
        val t0 = 2_000_000L
        SessionTracker.onRunning(t0)
        SessionTracker.onDown(t0 + 1_000, "пауза: слабая сеть")
        SessionTracker.onRunning(t0 + 2_000)
        SessionTracker.onDown(t0 + 3_000, "повтор")
        SessionTracker.onRunning(t0 + 4_000)
        SessionTracker.onReady(t0 + 9_000)
        val s = SessionTracker.state.value
        assertEquals(1, s.breaks.size)
        assertEquals(8_000L, s.breaks[0].durationMs(t0 + 20_000))
        assertEquals(null, s.openBreak)
    }

    @Test
    fun longGapStartsNewSession() {
        val t0 = 3_000_000L
        SessionTracker.onRunning(t0)
        SessionTracker.onStats(t0, 5.0, 1.0, 80)
        SessionTracker.onDown(t0 + 1_000, "сбой")
        val later = t0 + 1_000 + SessionTracker.NEW_SESSION_GAP_MS + 1
        assertEquals(later, SessionTracker.onRunning(later))
        assertEquals(0.0, SessionTracker.downMb(), 1e-9)
        assertTrue(SessionTracker.state.value.breaks.isEmpty())
    }

    @Test
    fun pingStatsAndWindow() {
        val t0 = 4_000_000L
        SessionTracker.onRunning(t0)
        SessionTracker.onStats(t0, null, null, 100)
        SessionTracker.onStats(t0 + 1_000, null, null, 300)
        SessionTracker.onStats(t0 + 2_000, null, null, 0) // нет замера — не считается
        SessionTracker.onStats(t0 + SessionTracker.PING_WINDOW_MS + 500, null, null, 200)
        val s = SessionTracker.state.value
        assertEquals(100L, s.pingMin)
        assertEquals(300L, s.pingMax)
        assertEquals(200L, s.pingAvg)
        assertEquals(listOf(300L, 200L), s.pings.map { it.ms })
    }

    @Test
    fun userStopReasons() {
        assertTrue(SessionTracker.isUserStop("плитка в шторке"))
        assertTrue(SessionTracker.isUserStop("кнопка в приложении"))
        assertTrue(SessionTracker.isUserStop("ярлык «Отключить»"))
        assertFalse(SessionTracker.isUserStop("перезапуск с новыми настройками"))
        assertFalse(SessionTracker.isUserStop("10 неудачных попыток восстановления подряд"))
        assertFalse(SessionTracker.isUserStop(null))
    }
}
