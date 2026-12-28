package com.wdtt.client.lite

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetCheckTest {
    @Test
    fun returnsAsSoonAsInternetIsBack() = runBlocking {
        var checks = 0
        assertTrue(InternetCheck.waitFor(5_000, stepMs = 1) { ++checks == 3 })
        assertEquals(3, checks)
    }

    @Test
    fun givesUpWhenInternetNeverReturns() = runBlocking {
        assertFalse(InternetCheck.waitFor(50, stepMs = 5) { false })
    }
}
