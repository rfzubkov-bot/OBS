package com.wdtt.client.ui.profiles

import com.wdtt.client.ConnectionProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionKeysTest {
    private fun key(id: String) = ConnectionProfile(id = id, name = id, peer = "", vkHashes = "", password = "", workersPerHash = 1, listenPort = 0)
    private val keys = listOf("a", "b", "c", "d", "e").map(::key)
    private val pings = mapOf("a" to 300L, "b" to -1L, "c" to 40L, "d" to 120L, "e" to 500L)

    @Test
    fun sortedBestToWorstAfterMeasurement() =
        assertEquals(listOf("c", "d", "a", "e", "b"), subscriptionKeys(keys, pings, "a", true).map { it.id })

    @Test
    fun orderKeptWhileMeasuring() =
        assertEquals(listOf("a", "b", "c", "d", "e"), subscriptionKeys(keys, pings + ("e" to 0L), "a", true).map { it.id })

    @Test
    fun activeKeyStaysVisibleWhenCollapsed() {
        val shown = subscriptionKeys(keys, pings, "b", false).map { it.id }
        assertEquals("c", shown.first())
        assertEquals("b", shown.last())
    }
}
