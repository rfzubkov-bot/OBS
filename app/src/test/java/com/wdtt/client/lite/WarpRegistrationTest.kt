package com.wdtt.client.lite

import com.wireguard.crypto.KeyPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WarpRegistrationTest {
    private val pub = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
    private fun answer(v4: String) = """{"id":"x","config":{"peers":[{"public_key":"$pub",
        "endpoint":{"v4":"$v4","host":"h:2408"}}],"interface":{"addresses":{"v4":"172.16.0.2","v6":"::1"}}}}"""

    @Test fun answerBecomesProfile() {
        val link = WarpRegistration.link(KeyPair().privateKey, answer("162.159.192.8:0"))!!
        val p = ProxyLinks.profile(link)!!
        assertEquals("WARP", p.name)
        assertEquals("162.159.192.8:2408", p.peer)
        assertTrue(p.isProxy && p.isWarp)
        assertEquals("WARP", ProxyLinks.info(link)!!.title)
        // Ключ в ссылке без символов, которые ломают адрес.
        assertFalse(link.substringAfter("://").substringBefore('@').any { it in "+/=" })
        assertTrue(link.contains("pub=bmXOC-F1FxEMF9dyiK2H5_1SUtzH0JuVo51h2wPfgyo&ip=172.16.0.2"))
        assertFalse(DailyReport.mask("ключ $link").contains(link.substringAfter("://").substringBefore('@')))
    }

    @Test fun brokenAnswers() {
        assertNull(WarpRegistration.link(KeyPair().privateKey, "{}"))
        assertNull(WarpRegistration.link(KeyPair().privateKey, answer(":0")))
    }
}
