package com.wdtt.client.lite

import com.wdtt.client.SettingsStore
import com.wdtt.client.max.MaxFrames
import com.wdtt.client.max.PersonalMax
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaxTest {
    @Test fun framesRoundTrip() {
        val bytes = MaxFrames.encode(7, 19, mapOf("token" to "abc", "interactive" to true, "chatsCount" to 0, "n" to 1_700_000_000_000L))
        // Ответ сервера в том же формате (cmd=0 у запроса — проверяем разбор полей).
        val f = MaxFrames.decode(bytes)
        assertEquals(7, f.seq)
        assertEquals(19, f.opcode)
        assertEquals("abc", f.payload["token"])
        assertEquals(true, f.payload["interactive"])
        assertEquals(0L, f.payload["chatsCount"])
        assertEquals(1_700_000_000_000L, f.payload["n"])
    }

    @Test fun groupFromMaxUrl() {
        assertEquals("-123456", PersonalMax.groupFromUrl("https://web.max.ru/-123456"))
        assertEquals("987", PersonalMax.groupFromUrl("https://web.max.ru/chat/987"))
        assertEquals("55", PersonalMax.groupFromUrl("https://web.max.ru/?chat_id=55"))
        assertNull(PersonalMax.groupFromUrl("https://web.max.ru/"))
        assertNull(PersonalMax.groupFromUrl("https://evil.example/-123"))
    }

    @Test fun maxModeGoesToGoAsAccount() {
        assertEquals(SettingsStore.VK_AUTH_MAX, SettingsStore.normalizeVkAuthMode("max"))
        assertEquals(SettingsStore.VK_AUTH_ACCOUNT, SettingsStore.goVkAuthArg("max"))
        assertEquals(SettingsStore.VK_AUTH_TEAMS, SettingsStore.goVkAuthArg("teams"))
        assertTrue(SettingsStore.needsNoCallLink("max"))
        assertFalse(SettingsStore.needsNoCallLink("account"))
    }
}
