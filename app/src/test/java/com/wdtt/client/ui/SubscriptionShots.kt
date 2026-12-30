package com.wdtt.client.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.ProfileGroup
import com.wdtt.client.ProfileSubscription
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.ui.profiles.ProfilesScreen
import com.wdtt.client.ui.theme.ArdttTheme
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Снимки подписки: карточка, меню, настройки (build/outputs/roborazzi/sub_*.png). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h1500dp-xxhdpi")
class SubscriptionShots {
    @get:Rule val compose = createComposeRule()

    @OptIn(ExperimentalRoborazziApi::class, ExperimentalTestApi::class)
    @Test fun screens() {
        com.wdtt.client.testing.FakeAndroidKeyStore.install()
        val context = RuntimeEnvironment.getApplication()
        val store = ProfilesStore(context)
        runBlocking {
            store.saveGroup(ProfileGroup("g", "Моя подписка"))
            store.saveSubscription(
                ProfileSubscription(
                    "s", "Моя подписка", "https://example.com/sub", groupId = "g",
                    trafficLimitMb = 102400.0, remoteTrafficUsedMb = 12288.0,
                    lastSyncAt = System.currentTimeMillis() - 2 * 3_600_000L,
                ),
            )
            listOf("Нидерланды", "Германия", "Финляндия", "Швеция", "США").forEachIndexed { i, n ->
                store.saveProfile(
                    ConnectionProfile("k$i", n, "example.com:443", "", 1, 9000, "vless://x$i", groupId = "g", kind = ConnectionProfile.KIND_PROXY),
                    fromSubscriptionSync = true,
                )
            }
            store.saveProfile(ConnectionProfile("one", "Отдельный ключ", "example.org:443", "", 1, 9000, "vless://y", kind = ConnectionProfile.KIND_PROXY))
            SettingsStore(context).saveCurrentProfile("k0", "Нидерланды")
        }
        compose.setContent { ArdttTheme(themeMode = "light") { ProfilesScreen(SettingsStore(context)) } }
        compose.waitUntil(10_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("Моя подписка")).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/sub_1_list.png")
        compose.onNodeWithContentDescription("Действия с подпиской").performClick()
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/sub_2_menu.png")
        compose.onNodeWithText("Настройки обновления").performClick()
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/sub_3_settings.png")
    }
}
