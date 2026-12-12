package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepModeTest {
    @Test fun normalize() {
        assertEquals(SleepMode.BALANCED, SleepMode.normalize(null))
        assertEquals(SleepMode.BALANCED, SleepMode.normalize("junk"))
        assertEquals(SleepMode.HOLD, SleepMode.normalize(" HOLD "))
        assertEquals(SleepMode.SAVING, SleepMode.normalize("saving"))
    }

    @Test fun holdKeepsEverythingAwake() {
        assertFalse(SleepMode.lowPowerKeepalive(SleepMode.HOLD))
        assertNull(SleepMode.idleAfterMs(SleepMode.HOLD))
    }

    @Test fun savingParksSooner() {
        assertTrue(SleepMode.lowPowerKeepalive(SleepMode.SAVING))
        assertTrue(SleepMode.idleAfterMs(SleepMode.SAVING)!! < SleepMode.idleAfterMs(SleepMode.BALANCED)!!)
    }
}
