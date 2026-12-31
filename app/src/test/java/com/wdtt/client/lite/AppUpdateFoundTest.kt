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
        // Результат проверки из другого теста живёт в объекте — забываем, как после перезапуска.
        AppUpdate::class.java.getDeclaredField("lastCheck").apply { isAccessible = true }.set(AppUpdate, null)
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

    /**
     * 2.2.63: отказ системы — без окна и уведомления (обновление тихое); карточка говорит, что
     * настроить. Окно установки — только если пользователь сам нажал «Обновить».
     */
    @Test fun refusedInstallShowsHintWithoutPopups() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val shadow = org.robolectric.Shadows.shadowOf(app)
        shadow.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        val apk = java.io.File(app.cacheDir, "updates").apply { mkdirs() }.resolve("OBS.apk").apply { writeText("x") }
        val activities = com.wdtt.client.MainActivity.activeActivities
        // FileProvider под Windows не принимает пути с «\», поэтому окно установки подставное.
        val installer = { f: java.io.File -> android.content.Intent("install").putExtra("file", f.name).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
        val refused = "INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed for file"
        try {
            com.wdtt.client.MainActivity.activeActivities = 1
            AppUpdateWorker.onFailure(app, "INSTALL_FAILED_ABORTED: User rejected permissions", apk.path, "9.9.9", installer = installer)
            assertNull(UpdateBlock.hint.value)

            AppUpdateWorker.onFailure(app, refused, apk.path, "9.9.9", installer = installer)
            assertEquals(0, nm.size())
            assertNull(shadow.nextStartedActivity)
            assertEquals(UpdateBlock.Kind.VERIFICATION, UpdateBlock.hint.value?.kind)

            AppUpdateWorker.onFailure(app, refused, apk.path, "9.9.9", byUser = true, installer = installer)
            assertEquals("OBS.apk", shadow.nextStartedActivity.getStringExtra("file"))
            assertEquals(0, nm.size())
        } finally {
            com.wdtt.client.MainActivity.activeActivities = activities
            UpdateBlock.clear(app)
        }
    }

    @Test fun refusalKinds() {
        assertEquals(UpdateBlock.Kind.SAMSUNG_BLOCKER,
            UpdateBlock.classify("INSTALL_FAILED_ABORTED: Self update is blocked by unknown source package", "samsung"))
        assertEquals(UpdateBlock.Kind.VERIFICATION,
            UpdateBlock.classify("INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed", "realme"))
        assertEquals(UpdateBlock.Kind.XIAOMI, UpdateBlock.classify("INSTALL_FAILED_ABORTED: Permission denied", "Xiaomi"))
        assertEquals(UpdateBlock.Kind.OTHER, UpdateBlock.classify("INSTALL_FAILED_ABORTED: Permission denied", "vivo"))
    }

    @Test fun hintSurvivesRestartForSameVersionOnly() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        UpdateBlock.set(app, UpdateBlock.Kind.XIAOMI, "9.9.9")
        UpdateBlock.hint.value = null
        UpdateBlock.restore(app, "9.9.9")
        assertEquals(UpdateBlock.Kind.XIAOMI, UpdateBlock.hint.value?.kind)
        UpdateBlock.restore(app, "9.9.10")
        assertNull(UpdateBlock.hint.value)
    }
}
