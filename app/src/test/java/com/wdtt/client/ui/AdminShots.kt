package com.wdtt.client.ui

import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.lite.ReportDigest
import com.wdtt.client.servers.ObsDevice
import com.wdtt.client.ui.server.DeviceFailures
import com.wdtt.client.ui.profiles.ProfilesScreen
import com.wdtt.client.ui.theme.ArdttTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h760dp-xxhdpi")
class AdminShots {
    @get:Rule val compose = createComposeRule()

    @OptIn(ExperimentalRoborazziApi::class)
    @Test fun failures() {
        val d = ObsDevice("1", "", "", false, 0, 0, 0, model = "HONOR BKQ-N49", report = "сбоев связи: 11 · без связи 3 мин · обрывов 9")
        val digest = ReportDigest.Device(
            "2026-12-30 18:11", "3.0.1",
            listOf(
                ReportDigest.Cause("На телефоне пропадала сеть", 9, "Приложением не лечится: покрытие или Wi‑Fi."),
                ReportDigest.Cause("Телефон выгрузил приложение", 2, "Настройки → Запуск приложений → ОБС: вручную, все три галочки."),
            ),
            false,
        )
        compose.setContent { ArdttTheme(themeMode = "light") { androidx.compose.material3.Surface { Column(Modifier.padding(16.dp).fillMaxWidth()) { DeviceFailures(d, digest, true, null) {} } } } }
        captureScreenRoboImage("build/outputs/roborazzi/adm_1_closed.png")
        compose.onNodeWithContentDescription("Развернуть сбои").performClick()
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/adm_2_open.png")
    }

    @OptIn(ExperimentalRoborazziApi::class)
    @Test fun dark() {
        com.wdtt.client.testing.FakeAndroidKeyStore.install()
        val context = RuntimeEnvironment.getApplication()
        compose.setContent { ArdttTheme(themeMode = "dark") { androidx.compose.material3.Surface { com.wdtt.client.ui.home.SettingsScreen() } } }
        compose.waitForIdle()
        compose.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(androidx.compose.ui.test.hasText("Жидкое стекло"))
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/set_dark.png")
    }

    @OptIn(ExperimentalRoborazziApi::class)
    @Test fun profiles() {
        com.wdtt.client.testing.FakeAndroidKeyStore.install()
        val context = RuntimeEnvironment.getApplication()
        kotlinx.coroutines.runBlocking {
            ProfilesStore(context).saveProfile(com.wdtt.client.ConnectionProfile("one", "Ключ", "example.org:443", "", 1, 9000, "vless://y", kind = com.wdtt.client.ConnectionProfile.KIND_PROXY))
        }
        compose.setContent { ArdttTheme(themeMode = "light") { ProfilesScreen(SettingsStore(context)) } }
        compose.waitUntil(10_000) { compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Развернуть настройки")).fetchSemanticsNodes().isNotEmpty() }
        captureScreenRoboImage("build/outputs/roborazzi/prof_1_closed.png")
        compose.onNodeWithContentDescription("Развернуть настройки").performClick()
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/prof_2_open.png")
    }

    @OptIn(ExperimentalRoborazziApi::class)
    @Test fun banner() {
        compose.setContent {
            ArdttTheme(themeMode = "light") {
                androidx.compose.material3.Surface(Modifier.fillMaxSize()) {
                    Box {
                        com.wdtt.client.ui.home.FailuresCard(
                            3,
                            listOf(
                                com.wdtt.client.ui.home.Fix(
                                    "Телефон выгрузил приложение — 2",
                                    "Настройки → Батарея → Запуск приложений → ОБС: выключите «Автоматически» и включите все три переключателя.",
                                    "Открыть настройки",
                                ),
                                com.wdtt.client.ui.home.Fix("VPN сам встал на паузу: слабая сеть 2G — 1", "Выключите паузу.", "Выключить паузу"),
                            ),
                        ) {}
                    }
                }
            }
        }
        captureScreenRoboImage("build/outputs/roborazzi/ban_1_closed.png")
        compose.onNodeWithContentDescription("Развернуть").performClick()
        compose.waitForIdle()
        compose.onNode(androidx.compose.ui.test.hasText("Телефон выгрузил приложение — 2", substring = true)).performClick()
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/ban_2_open.png")
    }
}
