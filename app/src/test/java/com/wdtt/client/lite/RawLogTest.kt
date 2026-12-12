package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RawLogTest {
    @Test fun privateKeyMasked() {
        val l = RawLog.sanitize("║ PrivateKey = UJ2r9HN+S4quUU1PFKPFnWnMLL4U08Z09B88B/QitXw= ║")
        assertEquals("║ PrivateKey = *** ║", l)
    }

    @Test fun linkCredentialsMasked() {
        val l = RawLog.sanitize("key vless://b831381d-6324-4d53-ad4f-8cda48b30811@1.2.3.4:443?type=tcp#x")
        assertFalse(l.contains("b831381d"))
        assertEquals("key vless://***@1.2.3.4:443?type=tcp#x", l)
    }

    @Test fun appLinesGetTimeClientLinesKeepTheirs() {
        val now = java.util.Date(0)
        val app = RawLog.withTime("[СЕТЬ] Сеть пропала", now)
        assertEquals(true, app.matches(Regex("""\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2}\.\d{3} \[СЕТЬ] Сеть пропала""")))
        val go = "2026/12/09 10:03:57.316366 [ДИСП] Воркер #8 отключён"
        assertEquals(go, RawLog.withTime(go, now))
        val marker = "===== 04:32:17.851 клиент остановлен, код 141 ====="
        assertEquals(marker, RawLog.withTime(marker, now))
    }

    @Test fun ordinaryLinesUntouched() {
        val l = "[СТАТИСТИКА] Активных: 18 | Трафик: 1.00 МБ"
        assertEquals(l, RawLog.sanitize(l))
    }
}
