package com.wdtt.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.wdtt.client.lite.AppUpdate
import com.wdtt.client.lite.BackgroundGuard
import com.wdtt.client.lite.UpdateBlock
import com.wdtt.client.ui.home.BackgroundBanner
import com.wdtt.client.ui.home.UpdateBanner
import com.wdtt.client.ui.theme.ArdttTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 2.2.63: карточки «обновление не ставится само» и «система закрывает OBS» — для проверки глазами. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h900dp-xxhdpi")
class BannerScreenshots {
    @get:Rule val compose = createComposeRule()

    @After fun clear() {
        AppUpdate.available.value = null
        UpdateBlock.hint.value = null
        BackgroundGuard.hint.value = null
    }

    private fun frame(name: String, theme: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            ArdttTheme(themeMode = theme) {
                Box(Modifier.fillMaxWidth().height(420.dp).background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    private val app get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun updateHint(kind: UpdateBlock.Kind, name: String, theme: String) {
        // Автоустановка этой версии уже была — карточка не начнёт загрузку.
        AppUpdate.markAuto(app, "2.2.64")
        UpdateBlock.set(app, kind, "2.2.64")
        AppUpdate.available.value = AppUpdate.Release("2.2.64", "Быстрее уход с медленного пути", "OBS.apk", "", null, "")
        frame(name, theme) { UpdateBanner() }
    }

    private fun background(maker: String, batteryOk: Boolean, name: String, theme: String) {
        org.robolectric.shadows.ShadowBuild.setManufacturer(maker)
        val pm = app.getSystemService(android.os.PowerManager::class.java)
        org.robolectric.Shadows.shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, batteryOk)
        BackgroundGuard.onExit(app, reason = 3, timestamp = System.currentTimeMillis(), vpnOn = true)
        BackgroundGuard.refresh(app)
        frame(name, theme) { BackgroundBanner() }
    }

    @Test fun updateSamsungLight() = updateHint(UpdateBlock.Kind.SAMSUNG_BLOCKER, "update_samsung_light", "light")
    @Test fun updateXiaomiDark() = updateHint(UpdateBlock.Kind.XIAOMI, "update_xiaomi_dark", "dark")
    @Test fun updateConfirmOnceLight() = updateHint(UpdateBlock.Kind.CONFIRM_ONCE, "update_confirm_light", "light")

    @Test fun backgroundHuaweiLight() = background("HUAWEI", batteryOk = true, "background_huawei_light", "light")
    @Test fun backgroundXiaomiDark() = background("Xiaomi", batteryOk = false, "background_xiaomi_dark", "dark")
}
