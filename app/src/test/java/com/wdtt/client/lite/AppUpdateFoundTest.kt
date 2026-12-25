package com.wdtt.client.lite

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppUpdateFoundTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun release(v: String) = AppUpdate.Release(v, "Новое", "OBS-$v-arm64-v8a.apk", "https://x/a.apk", null, "https://x")

    /** Приложение закрылось до установки: при открытии сразу после проверки версия не теряется. */
    @Test fun foundVersionSurvivesRestart() = runBlocking {
        val prefs = context.getSharedPreferences("obs_update_check", Context.MODE_PRIVATE)
        prefs.edit().putLong("last_ms", System.currentTimeMillis()).commit()
        AppUpdate.saveFound(context, release("99.0.0"))
        assertEquals(AppUpdate.Check.Available(release("99.0.0")), AppUpdate.check(context, "открытие приложения"))
        assertEquals("99.0.0", AppUpdate.available.value?.version)
        AppUpdate.available.value = null
    }

    @Test fun installedVersionIsNotOfferedAgain() {
        AppUpdate.saveFound(context, release("0.0.1"))
        assertNull(AppUpdate.restoreFound(context))
    }

    /** Журнал 25.12: открыли через 6 минут после прошлой проверки — нужна новая. */
    @Test fun openingAfterAMinuteChecksAgain() {
        val now = 1_000_000_000L
        assertFalse(AppUpdate.skipByDisk("открытие приложения", now - 6 * 60_000, now, force = false))
        assertTrue(AppUpdate.skipByDisk("открытие приложения", now - 30_000, now, force = false))
    }
}
