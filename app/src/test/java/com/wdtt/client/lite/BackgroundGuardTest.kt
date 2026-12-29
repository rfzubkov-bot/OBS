package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.2.63: отчёты 26–29.12 — система закрывала OBS с включённым VPN. */
class BackgroundGuardTest {
    @Test fun brands() {
        assertEquals(BackgroundGuard.Brand.HUAWEI, BackgroundGuard.brand("HUAWEI"))
        assertEquals(BackgroundGuard.Brand.OPPO, BackgroundGuard.brand("realme"))
        assertEquals(BackgroundGuard.Brand.XIAOMI, BackgroundGuard.brand("Redmi"))
        assertEquals(BackgroundGuard.Brand.SAMSUNG, BackgroundGuard.brand("samsung"))
        assertEquals(BackgroundGuard.Brand.OTHER, BackgroundGuard.brand("Google"))
    }

    @Test fun onlyKillsWithVpnOnCount() {
        assertTrue(BackgroundGuard.counts(2, true))   // iAware / o-kill — сигнал системы
        assertTrue(BackgroundGuard.counts(3, true))   // нехватка памяти
        assertTrue(BackgroundGuard.counts(13, true))  // энергосбережение оболочки
        assertFalse(BackgroundGuard.counts(3, false)) // VPN был выключен
        assertFalse(BackgroundGuard.counts(16, true)) // обновление
        assertFalse(BackgroundGuard.counts(4, true))  // падение — не про фон
    }

    @Test fun dueAfterKillUntilDone() {
        val day = 24 * 3600_000L
        val now = 100 * day
        assertTrue(BackgroundGuard.due(killMs = now - day, doneMs = 0, nowMs = now, restricted = false))
        assertFalse(BackgroundGuard.due(killMs = now - day, doneMs = now - 1000, nowMs = now, restricted = false))
        assertTrue(BackgroundGuard.due(killMs = now, doneMs = now - 1000, nowMs = now + 1, restricted = false))
        assertFalse(BackgroundGuard.due(killMs = now - 8 * day, doneMs = 0, nowMs = now, restricted = false))
        assertTrue(BackgroundGuard.due(killMs = 0, doneMs = now - 2 * day, nowMs = now, restricted = true))
    }

    @Test fun batteryStepGoesFirst() {
        val h = BackgroundGuard.hintFor(BackgroundGuard.Brand.XIAOMI, batteryRestricted = true)
        assertTrue(h.text.startsWith("Сначала разрешите работу без оптимизации батареи"))
        assertTrue("Автозапуск" in h.text)
    }
}
