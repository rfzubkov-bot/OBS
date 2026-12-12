package com.wdtt.client.lite

import com.wdtt.client.lite.AutoSwitch.StallVerdict
import com.wdtt.client.lite.ProfileStatusClient.DirectReach
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeReturnTest {
    private val m = 60_000L

    @Test fun remembersHomeAndChecksAfterBackoff() {
        val h = HomeReturn()
        h.onAutoSwitch("home", "b", 0)
        assertEquals("home", h.homeId)
        assertFalse(h.tick("b", 4 * m))
        assertTrue(h.tick("b", 5 * m))
        h.onCheckStarted(5 * m)
        assertFalse(h.tick("b", 6 * m))
    }

    @Test fun chainKeepsFirstHome() {
        val h = HomeReturn()
        h.onAutoSwitch("home", "b", 0)
        h.onAutoSwitch("b", "c", m)
        assertEquals("home", h.homeId)
        assertTrue(h.tick("c", 7 * m))
    }

    @Test fun userChoiceForgetsHome() {
        val h = HomeReturn()
        h.onAutoSwitch("home", "b", 0)
        assertFalse(h.tick("x", 10 * m))
        assertNull(h.homeId)
    }

    @Test fun stableHomeForgets() {
        val h = HomeReturn()
        h.onAutoSwitch("home", "b", 0)
        h.onReturn(5 * m)
        assertFalse(h.tick("home", 6 * m))
        assertEquals("home", h.homeId)
        h.tick("home", 8 * m + 1)
        assertNull(h.homeId)
    }

    @Test fun bounceDoublesBackoffUpToMax() {
        val h = HomeReturn()
        h.onAutoSwitch("home", "b", 0)
        h.onReturn(5 * m)
        h.onAutoSwitch("home", "b", 6 * m)
        assertEquals(10 * m, h.backoffMs)
        assertFalse(h.tick("b", 15 * m))
        assertTrue(h.tick("b", 16 * m))
        repeat(10) {
            h.onReturn(100 * m)
            h.onAutoSwitch("home", "b", 101 * m)
        }
        assertEquals(HomeReturn.MAX_MS, h.backoffMs)
    }

    @Test fun roundRobinBackHomeCounts() {
        val h = HomeReturn()
        h.onAutoSwitch("home", "b", 0)
        h.onAutoSwitch("b", "home", m)
        assertFalse(h.tick("home", m))
        assertEquals(m, h.returnedAt)
    }

    @Test fun stallVerdicts() {
        assertEquals(StallVerdict.SERVER_OK, AutoSwitch.stallVerdict(DirectReach.OK, true, false))
        assertEquals(StallVerdict.NO_INTERNET, AutoSwitch.stallVerdict(DirectReach.NO_DNS, false, false))
        assertEquals(StallVerdict.NO_INTERNET, AutoSwitch.stallVerdict(DirectReach.NO_ANSWER, false, false))
        // Журнал 11.12, 17:34: имя сервера не нашлось — это не «сервер недоступен».
        assertEquals(StallVerdict.DNS_FAILED, AutoSwitch.stallVerdict(DirectReach.NO_DNS, true, false))
        assertEquals(StallVerdict.WHITELIST, AutoSwitch.stallVerdict(DirectReach.NO_ANSWER, true, true))
        assertEquals(StallVerdict.SERVER_DOWN, AutoSwitch.stallVerdict(DirectReach.NO_ANSWER, true, false))
    }

    @Test fun ipLiteral() {
        assertTrue(ProfileStatusClient.looksLikeIp("198.51.100.62"))
        assertTrue(ProfileStatusClient.looksLikeIp("2001:db8::1"))
        assertFalse(ProfileStatusClient.looksLikeIp("example.duckdns.org"))
        assertFalse(ProfileStatusClient.looksLikeIp(""))
    }

    @Test fun challengeHoldAfterFailure() {
        // 2.2.3: журнал Samsung 16:27 — ~15 запросов подряд к недоступному серверу.
        assertFalse(ProfileStatusClient.challengeOnHold(null, 50_000))
        assertTrue(ProfileStatusClient.challengeOnHold(50_000, 50_000))
        assertTrue(ProfileStatusClient.challengeOnHold(50_000, 59_999))
        assertFalse(ProfileStatusClient.challengeOnHold(50_000, 60_000))
    }
}
