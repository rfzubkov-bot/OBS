package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoPowerTest {
    @Test
    fun levelFollowsLoad() {
        val load = AutoPower.Load(0)
        assertEquals(PowerLevel.Balanced, load.level(5_000, 200_000, false))
        assertEquals(PowerLevel.Balanced, load.level(10_000, 2_000_000, false))
        assertEquals(PowerLevel.Balanced, load.level(15_000, 2_000_000, false))
        assertEquals(PowerLevel.Maximum, load.level(20_000, 2_000_000, false))
        assertEquals(PowerLevel.Maximum, load.level(60_000, 0, false))
        assertEquals(PowerLevel.Stable, load.level(85_000, 0, false))
        assertEquals(PowerLevel.Stable, load.level(90_000, 2_000_000, true))
    }

    @Test
    fun savingOnlyWithoutCharger() {
        assertEquals(true, AutoPower.saving(charging = false, percent = 20, powerSave = false))
        assertEquals(true, AutoPower.saving(charging = false, percent = 90, powerSave = true))
        assertEquals(false, AutoPower.saving(charging = true, percent = 10, powerSave = true))
        assertEquals(false, AutoPower.saving(charging = false, percent = -1, powerSave = false))
    }
}
