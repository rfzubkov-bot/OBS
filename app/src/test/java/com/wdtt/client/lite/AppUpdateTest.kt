package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    @Test fun versions() {
        assertTrue(AppUpdate.isNewer("1.0.0", "1.0.1"))
        assertTrue(AppUpdate.isNewer("1.2.9", "1.2.10"))
        assertTrue(AppUpdate.isNewer("1.9.9", "2.0.0"))
        assertTrue(AppUpdate.isNewer("1.1.0-beta1", "1.1.0"))
        assertTrue(AppUpdate.isNewer("1.0.0", "v1.1"))
        assertFalse(AppUpdate.isNewer("1.0.1", "1.0.0"))
        assertFalse(AppUpdate.isNewer("1.0.0", "1.0.0"))
        assertFalse(AppUpdate.isNewer("1.1.0", "1.1.0-beta1"))
    }

    @Test fun apkForDevice() {
        val names = listOf(
            "qwdtt-client-1.1.0-arm64-v8a.apk",
            "qwdtt-client-1.1.0-armeabi-v7a.apk",
            "qwdtt-client-1.1.0-x86_64.apk",
            "qwdtt-client-1.1.0-universal.apk",
        )
        assertEquals("qwdtt-client-1.1.0-arm64-v8a.apk", AppUpdate.pickApk(names, listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("qwdtt-client-1.1.0-armeabi-v7a.apk", AppUpdate.pickApk(names, listOf("armeabi-v7a")))
        assertEquals("qwdtt-client-1.1.0-universal.apk", AppUpdate.pickApk(names, listOf("riscv64")))
    }

    /** While the RAW tunnel is up, GitHub is tried through it first (networks with whitelists). */
    @Test fun updatesGoThroughTheTunnelFirstWhileItIsUp() {
        assertEquals(listOf(java.net.Proxy.NO_PROXY), AppUpdate.routes(tunnelUp = false))
        val up = AppUpdate.routes(tunnelUp = true)
        assertEquals(2, up.size)
        assertEquals(java.net.Proxy.Type.HTTP, up[0].type())
        val at = up[0].address() as java.net.InetSocketAddress
        assertEquals("127.0.0.1:${at.port}", AppUpdate.TUNNEL_PROXY)
        assertEquals("127.0.0.1", at.hostString)
        assertEquals(java.net.Proxy.NO_PROXY, up[1])
    }

    @Test
    fun backgroundCheckIsRareAndDoesNotInterruptDownloads() {
        val gap = AppUpdate.VPN_CHECK_GAP_MS
        assertTrue(AppUpdate.backgroundDue(0L, 10 * gap, 1_000))
        assertFalse(AppUpdate.backgroundDue(10 * gap, 10 * gap + 300_000, 1_000))
        assertTrue(AppUpdate.backgroundDue(10 * gap, 11 * gap, 1_000))
        assertFalse(AppUpdate.backgroundDue(0L, 10 * gap, AppUpdate.BUSY_BYTES))
        // Часы перевели назад: проверка не застревает.
        assertTrue(AppUpdate.backgroundDue(10 * gap, gap, 1_000))
    }

    @Test
    fun autoInstallTriesAVersionOnceADay() {
        val day = 24 * 3600_000L
        org.junit.Assert.assertTrue(AppUpdate.autoDue(null, 0L, "2.2.46", day))
        org.junit.Assert.assertTrue(AppUpdate.autoDue("2.2.45", day, "2.2.46", day + 1))
        org.junit.Assert.assertFalse(AppUpdate.autoDue("2.2.46", day, "2.2.46", day + 1))
        org.junit.Assert.assertTrue(AppUpdate.autoDue("2.2.46", day, "2.2.46", 2 * day))
    }
}
