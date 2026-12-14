package com.wdtt.client.lite

import com.wdtt.client.WhitelistProbe
import com.wdtt.client.vkauth.VkAccountHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class Release2213Test {
    @Test fun updateCheckResultIsReusedForTenMinutesUnlessForced() {
        val now = 1_000_000_000L
        assertTrue(AppUpdate.reusable(now - 60_000, now, force = false))
        assertFalse(AppUpdate.reusable(now - AppUpdate.CHECK_REUSE_MS, now, force = false))
        assertFalse(AppUpdate.reusable(now - 60_000, now, force = true))
        assertFalse(AppUpdate.reusable(0, now, force = false))
    }

    @Test fun whitelistSuspectAtMostOncePerMinute() {
        assertTrue(WhitelistProbe.suspectAllowed(0, 100_000))
        assertFalse(WhitelistProbe.suspectAllowed(100_000, 130_000))
        assertTrue(WhitelistProbe.suspectAllowed(100_000, 160_000))
    }

    @Test fun siteCheckReasons() {
        assertEquals(SiteCheck.Reason.DNS, SiteCheck.classify(UnknownHostException("x"), 0, false))
        assertEquals(SiteCheck.Reason.TIMEOUT, SiteCheck.classify(SocketTimeoutException(), 0, false))
        assertEquals(SiteCheck.Reason.STALL, SiteCheck.classify(SocketTimeoutException(), 18 * 1024, true))
        assertEquals(SiteCheck.Reason.CUT, SiteCheck.classify(SocketTimeoutException(), 40 * 1024, true))
        assertEquals(SiteCheck.Reason.TLS, SiteCheck.classify(SSLHandshakeException("x"), 0, false))
        assertEquals(SiteCheck.Reason.RESET, SiteCheck.classify(SocketException("Connection reset"), 0, false))
        assertEquals(SiteCheck.Reason.NO_CONNECT, SiteCheck.classify(ConnectException("refused"), 0, false))
        assertTrue(SiteCheck.words(SiteCheck.Outcome(SiteCheck.Reason.STALL, bytes = 16 * 1024)).contains("16 КБ"))
    }

    @Test fun vkLoginVerdict() {
        assertEquals(VkAccountHealth.State.OK, VkAccountHealth.verdict(200, null))
        assertEquals(VkAccountHealth.State.BROKEN, VkAccountHealth.verdict(302, "https://m.vk.com/login?to=feed"))
        assertEquals(VkAccountHealth.State.UNKNOWN, VkAccountHealth.verdict(302, "https://m.vk.com/feed?x=1"))
        assertEquals(VkAccountHealth.State.UNKNOWN, VkAccountHealth.verdict(500, null))
    }

    @Test fun failureReportOnlyForFailures() {
        assertFalse(FailureReport.isFailure("кнопка в приложении"))
        assertFalse(FailureReport.isFailure("плитка в шторке"))
        assertFalse(FailureReport.isFailure("перезапуск с новыми настройками"))
        assertFalse(FailureReport.isFailure(null))
        assertTrue(FailureReport.isFailure("система остановила службу VPN"))
        assertTrue(FailureReport.isFailure("ошибка запуска: timeout"))
        assertTrue(FailureReport.due(0, 1))
        assertFalse(FailureReport.due(1_000, 1_000 + 60_000))
    }
}
