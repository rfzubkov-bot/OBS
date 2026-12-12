package com.wdtt.client.vkauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VkWebCallsTest {
    @Test
    fun joinLinkGivesHash() {
        val r = VkWebCalls.parseStart("""{"response":{"join_link":"https://vk.com/call/join/AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcdefg"}}""")
        assertTrue(r is VkWebCalls.Start.Ok)
        assertEquals("AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcdefg", (r as VkWebCalls.Start.Ok).hash)
    }

    @Test
    fun captchaIsRecognised() {
        val r = VkWebCalls.parseStart("""{"error":{"error_code":14,"error_msg":"Captcha needed","captcha_sid":"123","captcha_ts":"1700000000.1","captcha_attempt":1,"redirect_uri":"https://id.vk.ru/not_robot_captcha?x=1"}}""")
        assertTrue(r is VkWebCalls.Start.Captcha)
        r as VkWebCalls.Start.Captcha
        assertEquals("123", r.sid)
        assertEquals("1", r.attempt)
        assertTrue(r.redirectUri.startsWith("https://id.vk.ru/"))
    }

    @Test
    fun expiredTokenAsksForAuth() {
        val r = VkWebCalls.parseStart("""{"error":{"error_code":5,"error_msg":"User authorization failed"}}""")
        assertTrue(r is VkWebCalls.Start.Fail)
        assertEquals(CallHashErrorKind.AuthRequired, (r as VkWebCalls.Start.Fail).failure.kind)
    }
}
