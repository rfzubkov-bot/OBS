package com.wdtt.client.lite

import com.wdtt.client.renameBrand
import org.junit.Assert.assertEquals
import org.junit.Test

class LogRepeatsTest {
    @Test fun foldsRepeats() {
        val r = LogRepeats(windowMs = 10_000)
        fun err(id: Int) = "2026/12/30 08:53:17 [Error] [$id] websocket: failed to dial > EOF"
        assertEquals(listOf(err(1)), r.accept(err(1), 0))
        repeat(5) { assertEquals(emptyList<String>(), r.accept(err(it + 2), 100)) }
        assertEquals(listOf("обычная строка"), r.accept("обычная строка", 200))
        assertEquals(
            listOf("[ЖУРНАЛ] Ещё 5 раз: [Error] [1] websocket: failed to dial > EOF", "дальше"),
            r.accept("дальше", 20_000),
        )
    }

    @Test fun oldBrandNames() {
        assertEquals("ОБС · Нидерланды", renameBrand("OBS · Нидерланды"))
        assertEquals("ОБС", renameBrand("OBS"))
        assertEquals("OBSIDIAN", renameBrand("OBSIDIAN"))
    }
}
