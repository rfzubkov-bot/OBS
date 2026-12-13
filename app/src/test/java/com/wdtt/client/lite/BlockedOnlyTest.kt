package com.wdtt.client.lite

import com.wdtt.client.BlockedOnly
import com.wdtt.client.WhitelistProbe.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BlockedOnlyTest {
    @Test fun offWithWhitelistsOrSwitchOff() {
        assertTrue(BlockedOnly.wanted(true, Status.OPEN))
        assertTrue(BlockedOnly.wanted(true, Status.UNKNOWN))
        assertFalse(BlockedOnly.wanted(true, Status.WHITELIST))
        assertFalse(BlockedOnly.wanted(false, Status.OPEN))
    }

    @Test fun routesAreBlockedPlusDnsPlusTunnel() {
        val r = BlockedOnly.allowedIps(listOf("157.240.0.0/16", "149.154.160.0/20"), listOf("1.1.1.1", "not-an-ip", " 77.88.8.8 "))
        assertEquals(
            "157.240.0.0/16,149.154.160.0/20,1.1.1.1/32,77.88.8.8/32,10.66.0.0/16,10.67.0.0/16",
            r,
        )
    }

    @Test fun assetFitsRouteLimitAndCoversBigServices() {
        val f = listOf("src/main/assets/blocked_ipv4.txt", "app/src/main/assets/blocked_ipv4.txt").map(::File).first { it.exists() }
        val nets = f.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        assertTrue("слишком много маршрутов: ${nets.size}", nets.size in 1000..4500)
        fun covered(ip: String): Boolean {
            val a = ip.split('.').map { it.toLong() }.fold(0L) { acc, x -> acc * 256 + x }
            return nets.any { n ->
                val (base, len) = n.split('/')
                val b = base.split('.').map { it.toLong() }.fold(0L) { acc, x -> acc * 256 + x }
                val mask = if (len.toInt() == 0) 0L else (0xFFFFFFFFL shl (32 - len.toInt())) and 0xFFFFFFFFL
                (a and mask) == (b and mask)
            }
        }
        // Instagram/Facebook, YouTube/Google, X, Telegram.
        listOf("157.240.1.35", "142.250.74.46", "104.244.42.1", "149.154.167.99").forEach {
            assertTrue("$it не в списке", covered(it))
        }
    }
}
