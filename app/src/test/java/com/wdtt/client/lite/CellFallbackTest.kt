package com.wdtt.client.lite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.2.63: отчёт S942B 28.12 — Wi‑Fi без интернета 12 минут, Android на мобильную не перешёл. */
class CellFallbackTest {
    @Test fun triesCellularOnlyFromWifiWithMobileData() {
        assertTrue(CellFallback.shouldTry(onWifi = true, hasCellular = true, dataEnabled = true, already = false))
        assertFalse(CellFallback.shouldTry(onWifi = false, hasCellular = true, dataEnabled = true, already = false))
        assertFalse(CellFallback.shouldTry(onWifi = true, hasCellular = false, dataEnabled = true, already = false))
        assertFalse(CellFallback.shouldTry(onWifi = true, hasCellular = true, dataEnabled = false, already = false))
        assertFalse(CellFallback.shouldTry(onWifi = true, hasCellular = true, dataEnabled = true, already = true))
    }
}
