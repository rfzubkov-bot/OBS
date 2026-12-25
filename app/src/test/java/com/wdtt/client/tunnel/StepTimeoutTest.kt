package com.wdtt.client.tunnel

import org.junit.Assert.assertEquals
import org.junit.Test

class StepTimeoutTest {
    @Test
    fun timerNeverStopsALiveTunnel() {
        assertEquals(StepTimeoutAction.IGNORE, stepTimeoutAction(connected = true, clientAlive = true))
        assertEquals(StepTimeoutAction.KEEP_TRYING, stepTimeoutAction(connected = false, clientAlive = true))
        assertEquals(StepTimeoutAction.STOP, stepTimeoutAction(connected = false, clientAlive = false))
    }
}
