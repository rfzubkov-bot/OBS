package com.wdtt.client.lite

import com.wdtt.client.TunnelWidgetSmallProvider.Companion.state
import com.wdtt.client.TunnelWidgetSmallProvider.State
import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetSmallStateTest {
    @Test fun states() {
        assertEquals(State.OFF, state(running = false, connecting = false, paused = false))
        assertEquals(State.CONNECTING, state(running = true, connecting = true, paused = false))
        assertEquals(State.ON, state(running = true, connecting = false, paused = false))
        assertEquals(State.PAUSED, state(running = false, connecting = false, paused = true))
    }
}
