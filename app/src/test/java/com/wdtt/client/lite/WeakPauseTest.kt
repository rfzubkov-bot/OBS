package com.wdtt.client.lite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

class WeakPauseTest {
    private val fmt = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)
    private val since = fmt.parse("2026/12/31 10:00:00")!!.time

    @Test fun onlyPauseAfterStart() {
        val line = "[СЕТЬ] Слабая сеть (2G) — VPN на паузе"
        assertTrue(Incidents.weakPause(listOf("2026/12/31 10:00:12.000 $line"), since))
        assertFalse(Incidents.weakPause(listOf("2026/12/31 09:00:00.000 $line"), since))
        assertFalse(Incidents.weakPause(listOf("2026/12/31 10:00:12.000 [ПАУЗА] Сети нет"), since))
    }
}
