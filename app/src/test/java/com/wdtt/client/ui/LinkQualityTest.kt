package com.wdtt.client.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkQualityTest {
    @Test fun ping() {
        assertNull(LinkQuality.ofPing(0))
        assertEquals(listOf(LinkQuality.Best, LinkQuality.Good, LinkQuality.Good, LinkQuality.Bad), listOf(99L, 100L, 199L, 200L).map(LinkQuality::ofPing))
    }

    @Test fun signal() {
        assertEquals(listOf(LinkQuality.Best, LinkQuality.Good, LinkQuality.Good, LinkQuality.Bad), listOf(-85, -86, -110, -111).map(LinkQuality::ofSignal))
    }
}
