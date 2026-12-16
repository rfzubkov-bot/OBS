package com.wdtt.client.lite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Release2220Test {
    /** Временный переход на другой канал входа — не обрыв: уведомления «Подключение оборвалось» нет. */
    @Test
    fun channelFallbackIsNotFailure() {
        assertFalse(FailureReport.isFailure("Переход на прямой путь"))
        assertFalse(FailureReport.isFailure("Переход на VK Teams"))
        assertTrue(FailureReport.isFailure("MAX: MAX не ответил вовремя"))
    }
}
