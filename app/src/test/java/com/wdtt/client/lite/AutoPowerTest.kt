package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoPowerTest {
    @Test
    fun levels() {
        assertEquals(PowerLevel.Maximum, AutoPower.level(charging = true, wifi = true, percent = 10, powerSave = false))
        assertEquals(PowerLevel.Balanced, AutoPower.level(charging = true, wifi = false, percent = 90, powerSave = false))
        assertEquals(PowerLevel.Balanced, AutoPower.level(charging = false, wifi = true, percent = 90, powerSave = false))
        assertEquals(PowerLevel.Stable, AutoPower.level(charging = false, wifi = true, percent = 20, powerSave = false))
        assertEquals(PowerLevel.Stable, AutoPower.level(charging = false, wifi = false, percent = 90, powerSave = true))
        assertEquals(PowerLevel.Balanced, AutoPower.level(charging = false, wifi = false, percent = -1, powerSave = false))
    }
}
