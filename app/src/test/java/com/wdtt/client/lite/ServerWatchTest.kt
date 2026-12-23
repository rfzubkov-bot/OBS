package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerWatchTest {
    @Test
    fun countsFailsOnlyAfterFirstAnswer() {
        assertEquals(-1, ServerWatchWorker.next(-1, answered = false))
        assertEquals(0, ServerWatchWorker.next(-1, answered = true))
        assertEquals(2, ServerWatchWorker.next(1, answered = false))
        assertEquals(0, ServerWatchWorker.next(5, answered = true))
    }
}
