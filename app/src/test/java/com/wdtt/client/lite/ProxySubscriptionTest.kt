package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProxySubscriptionTest {
    private val sample = listOf(
        "#profile-update-interval: 6",
        "#profile-title: base64:" + Base64.getEncoder().encodeToString("Тест 🐋".toByteArray()),
        "#announce: base64:" + Base64.getEncoder().encodeToString("hello".toByteArray()),
        "vless://b831381d-6324-4d53-ad4f-8cda48b30811@203.0.113.5:443?type=tcp&security=reality&sni=a.example&fp=firefox&pbk=abc&sid=01#%F0%9F%87%A9%F0%9F%87%AA%20Germany",
        "trojan://secret@203.0.113.6:443?type=tcp&security=tls&sni=b.example#%F0%9F%87%B7%F0%9F%87%BA%20Russia",
    ).joinToString("\n")

    @Test fun base64SubscriptionWithHeaderLines() {
        val body = Base64.getEncoder().encodeToString(sample.toByteArray())
        val parsed = ProfileImport.parse(body)!!
        assertEquals(2, parsed.profiles.size)
        assertTrue(parsed.profiles.all { it.kind == ConnectionProfile.KIND_PROXY })
        assertEquals("203.0.113.5:443", parsed.profiles[0].peer)
        assertEquals("Тест 🐋", parsed.suggestedName)
    }

    @Test fun plainSubscriptionWithHeaderLines() {
        val parsed = ProfileImport.parse(sample)!!
        assertEquals(2, parsed.profiles.size)
    }

    /** The real body of the reported subscription, when present locally (never committed). */
    @Test fun realBodyIfPresent() {
        val f = File(System.getenv("OBS_SUB_BODY") ?: return)
        if (!f.exists()) return
        val parsed = ProfileImport.parse(f.readText())
        println("REAL: ${parsed?.profiles?.size} profiles, name=${parsed?.suggestedName}, kinds=${parsed?.profiles?.map { it.kind }?.distinct()}")
        assertTrue((parsed?.profiles?.size ?: 0) > 0)
    }
}
