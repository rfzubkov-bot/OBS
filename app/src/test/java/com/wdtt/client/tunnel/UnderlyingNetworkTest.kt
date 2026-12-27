package com.wdtt.client.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class UnderlyingNetworkTest {
    private val wifi = "100" to "wifi|validated=true|internet=true"
    private val cell = "101" to "cell|validated=true|internet=true"

    @Test fun mobileNextToWifiIsNotAChange() {
        assertEquals(underlyingFingerprint(listOf(wifi)), underlyingFingerprint(listOf(cell, wifi)))
    }

    @Test fun realTransitionsAreChanges() {
        val onWifi = underlyingFingerprint(listOf(wifi, cell))
        val onCell = underlyingFingerprint(listOf(cell))
        assertNotEquals(onWifi, onCell)
        assertNotEquals(onWifi, underlyingFingerprint(listOf("102" to wifi.second)))
        assertNotEquals(onCell, underlyingFingerprint(listOf("103" to cell.second)))
        assertEquals("", underlyingFingerprint(emptyList()))
    }
}
