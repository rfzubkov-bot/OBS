package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfilePingTest {
    @Test
    fun readsWarpAnswer() {
        assertEquals(84L, ProfilePing.warpMs("WARP_PING 84"))
        assertNull(ProfilePing.warpMs("WARP_PING 0"))
        assertNull(ProfilePing.warpMs("2026/12/28 21:00:00 [WARP] Cloudflare отвечает: 84 мс"))
    }
}
