package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import com.wdtt.client.ProfileSubscription
import com.wdtt.client.mergeSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionMergeTest {
    private fun key(id: String, name: String, link: String, traffic: Double = 0.0) =
        ConnectionProfile(id, name, "example.com:443", "", 1, 9000, link, traffic, kind = ConnectionProfile.KIND_PROXY)

    @Test fun refreshKeepsIdsAndTraffic() {
        val old = listOf(key("1", "NL", "vless://a", 5.0), key("2", "DE", "vless://b"), key("3", "FI", "vless://c"))
        // NL прежний, у DE сменился ключ, FI пропал, SE новый.
        val fresh = listOf(key("n1", "NL", "vless://a"), key("n2", "DE", "vless://b2"), key("n4", "SE", "vless://d"))
        val merge = mergeSubscription(old, fresh, "g")
        assertEquals(listOf("1", "2", "n4"), merge.save.map { it.id })
        assertEquals(5.0, merge.save.first().trafficMb, 0.0)
        assertEquals("vless://b2", merge.save[1].password)
        assertEquals(listOf("3"), merge.removed)
        assertTrue(merge.save.all { it.groupId == "g" })
    }

    @Test fun dueByOwnInterval() {
        val sub = ProfileSubscription("s", "S", "https://example.com/sub", lastSyncAt = 0L, autoHours = 6)
        assertTrue(sub.isDue(6 * 3_600_000L))
        assertFalse(sub.isDue(6 * 3_600_000L - 1))
        assertFalse(sub.copy(autoHours = 0).isDue(Long.MAX_VALUE))
    }

    @Test fun webAddressIsNotAProxyKey() {
        assertFalse(ProxyLinks.isProxyLink("https://example.com/sub/abc"))
        assertFalse(ProxyLinks.isProxyLink("https://user:pw@example.com:443/sub/abc"))
        assertNull(ProxyLinks.info("http://example.com:8080"))
        assertEquals("HTTPS", ProxyLinks.info("https://user:pw@example.com:443#x")?.title)
        assertEquals(1080, ProxyLinks.info("socks5://u:p@example.com:1080")?.port)
        assertEquals(443, ProxyLinks.info("hy2://pw@example.com")?.port)
    }
}
