package com.wdtt.client.lite

import com.wdtt.client.NotificationFace
import com.wdtt.client.NotificationFace.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFaceTest {
    @Test fun statesFromServiceText() {
        assertEquals(State.CONNECTING, NotificationFace.state("Подключение...", connecting = false))
        assertEquals(State.CONNECTING, NotificationFace.state("Вход в звонок VK", connecting = true))
        assertEquals(State.RESTORING, NotificationFace.state("Переподключение...", connecting = false))
        assertEquals(State.RESTORING, NotificationFace.state("Восстановление после сна...", connecting = false))
        assertEquals(State.WAITING, NotificationFace.state("Ожидание сети...", connecting = false))
        assertEquals(State.PAUSED, NotificationFace.state("Пауза: доверенная сеть «Дом»", connecting = false))
        assertEquals(State.CONNECTED, NotificationFace.state("↓ 1.2 МБ ↑ 300 КБ · 80 мс", connecting = false))
    }

    @Test fun titleShowsRouteSubTextShowsWhitelist() {
        assertEquals("Через VK Teams", NotificationFace.title(true, direct = false, via = "VK Teams"))
        // При белых списках прямой путь закрыт — даже если флаг ещё не сброшен.
        assertEquals("Через MAX", NotificationFace.title(true, direct = true, via = "MAX"))
        assertEquals("Напрямую через сервер", NotificationFace.title(false, direct = true, via = "VK"))
        assertEquals("Через VK Teams ❄", NotificationFace.title(null, direct = false, via = "VK Teams", winter = true))
        assertEquals("Белые списки", NotificationFace.subText(true))
        assertEquals("Без белых списков", NotificationFace.subText(false))
        assertEquals(null, NotificationFace.subText(null))
        assertEquals("Трафик: 0.22 МБ | Пинг: 138 мс", NotificationFace.dropActive("Активных: 22 | Трафик: 0.22 МБ | Пинг: 138 мс"))
    }

    @Test fun nextProfileCycles() {
        assertEquals("b", NotificationFace.nextProfile(listOf("a", "b", "c"), "a"))
        assertEquals("a", NotificationFace.nextProfile(listOf("a", "b", "c"), "c"))
        assertEquals("a", NotificationFace.nextProfile(listOf("a", "b"), "unknown"))
        assertEquals(null, NotificationFace.nextProfile(listOf("a"), "a"))
    }

    @Test fun statsThrottledButStateAndTitleImmediate() {
        val c = State.CONNECTED
        // Только цифры, прошло 2 с — ждём.
        assertFalse(NotificationFace.shouldPost("t", "a", c, 0, "t", "b", c, 2_000))
        // Прошло 5 с — обновляем.
        assertTrue(NotificationFace.shouldPost("t", "a", c, 0, "t", "b", c, 5_000))
        // Сменился заголовок (белые списки) — сразу.
        assertTrue(NotificationFace.shouldPost("t", "a", c, 0, "t2", "a", c, 100))
        // Сменилось состояние — сразу.
        assertTrue(NotificationFace.shouldPost("t", "a", c, 0, "t", "Переподключение...", State.RESTORING, 100))
        // Ничего не изменилось — не трогаем.
        assertFalse(NotificationFace.shouldPost("t", "a", c, 0, "t", "a", c, 60_000))
    }

    @Test fun connectingBodyNamesStage() {
        assertEquals("Подключается…", NotificationFace.body(State.CONNECTING, "Подключение..."))
        assertEquals("Подключается: вход в звонок VK", NotificationFace.body(State.CONNECTING, "Вход в звонок VK"))
    }
}
