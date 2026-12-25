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

    /** Журнал 25.12: Android отклонил тихую установку, и пользователь об этом не узнал. */
    @Test fun refusedInstallOffersSystemInstaller() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val shadow = org.robolectric.Shadows.shadowOf(app)
        shadow.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        val apk = java.io.File(app.cacheDir, "updates").apply { mkdirs() }.resolve("OBS.apk").apply { writeText("x") }
        val activities = com.wdtt.client.MainActivity.activeActivities
        try {
            com.wdtt.client.MainActivity.activeActivities = 0
            AppUpdateWorker.onFailure(app, "INSTALL_FAILED_ABORTED: User rejected permissions", apk.path, "9.9.9")
            assertEquals(0, nm.size())

            // FileProvider под Windows не принимает пути с «\», поэтому окно установки подставное.
            val installer = { f: java.io.File -> android.content.Intent("install").putExtra("file", f.name).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
            val refused = "INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed for file"
            AppUpdateWorker.onFailure(app, refused, apk.path, "9.9.9", installer)
            assertEquals(1, nm.size())
            assertNull(shadow.nextStartedActivity)

            com.wdtt.client.MainActivity.activeActivities = 1
            AppUpdateWorker.onFailure(app, refused, apk.path, "9.9.9", installer)
            assertEquals("OBS.apk", shadow.nextStartedActivity.getStringExtra("file"))
            assertEquals("Обновление не установлено.", AppUpdate.error.value)
        } finally {
            com.wdtt.client.MainActivity.activeActivities = activities
            AppUpdate.error.value = null
        }
    }
}
