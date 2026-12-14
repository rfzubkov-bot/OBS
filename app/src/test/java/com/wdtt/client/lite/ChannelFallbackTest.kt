package com.wdtt.client.lite

import com.wdtt.client.SettingsStore.Companion.VK_AUTH_ACCOUNT
import com.wdtt.client.SettingsStore.Companion.VK_AUTH_DIRECT
import com.wdtt.client.SettingsStore.Companion.VK_AUTH_MAX
import com.wdtt.client.SettingsStore.Companion.VK_AUTH_TEAMS
import com.wdtt.client.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChannelFallbackTest {
    private val all: (String) -> Boolean = { true }

    @Test fun cyclesDirectTeamsAccountMax() {
        assertEquals(VK_AUTH_TEAMS, ChannelFallback.next(VK_AUTH_DIRECT, emptySet(), all))
        assertEquals(VK_AUTH_ACCOUNT, ChannelFallback.next(VK_AUTH_TEAMS, emptySet(), all))
        assertEquals(VK_AUTH_MAX, ChannelFallback.next(VK_AUTH_ACCOUNT, emptySet(), all))
        assertEquals(VK_AUTH_DIRECT, ChannelFallback.next(VK_AUTH_MAX, emptySet(), all))
    }

    @Test fun skipsUnavailableAndTried() {
        // Нет входа в аккаунт VK и MAX: после VK Teams — снова прямой.
        assertEquals(VK_AUTH_DIRECT, ChannelFallback.next(VK_AUTH_TEAMS, emptySet()) { it == VK_AUTH_DIRECT || it == VK_AUTH_TEAMS })
        assertNull(ChannelFallback.next(VK_AUTH_MAX, setOf(VK_AUTH_DIRECT, VK_AUTH_TEAMS, VK_AUTH_ACCOUNT), all))
    }

    @Test fun overrideExpires() {
        ChannelFallback.reset()
        assertEquals(VK_AUTH_ACCOUNT, ChannelFallback.onFailed(VK_AUTH_TEAMS, { it != VK_AUTH_DIRECT }, nowMs = 1_000))
        assertEquals(VK_AUTH_ACCOUNT, ChannelFallback.effective(VK_AUTH_TEAMS, nowMs = 2_000))
        assertEquals(VK_AUTH_TEAMS, ChannelFallback.effective(VK_AUTH_TEAMS, nowMs = 1_000 + ChannelFallback.OVERRIDE_TTL_MS))
        ChannelFallback.reset()
    }

    @Test fun directGoesToGoAsTeams() {
        assertEquals(VK_AUTH_DIRECT, SettingsStore.normalizeVkAuthMode("direct"))
        assertEquals(VK_AUTH_TEAMS, SettingsStore.goVkAuthArg("direct"))
    }
}
