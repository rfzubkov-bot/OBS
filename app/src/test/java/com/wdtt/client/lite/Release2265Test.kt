package com.wdtt.client.lite

import com.wdtt.client.WhitelistProbe.Status
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Release2265Test {
    @Test
    fun warpRefusedOnlyUnderWhitelist() {
        assertTrue(WarpGuard.blocks(true, Status.WHITELIST))
        assertFalse(WarpGuard.blocks(true, Status.OPEN))
        assertFalse(WarpGuard.blocks(true, Status.UNKNOWN))
        assertFalse(WarpGuard.blocks(false, Status.WHITELIST))
    }

    @Test
    fun maxLoginExpiryRecognised() {
        assertTrue(ChannelFallback.maxLoginExpired("MAX отклонил сессию. Войдите в MAX заново."))
        assertTrue(ChannelFallback.maxLoginExpired("Привяжите MAX повторно"))
        assertFalse(ChannelFallback.maxLoginExpired("MAX отказал: too.many.requests"))
        assertFalse(ChannelFallback.maxLoginExpired("timeout"))
    }
}
