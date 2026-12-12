package com.wdtt.client

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.wdtt.client.servers.OwnServer
import com.wdtt.client.servers.OwnServerStore
import com.wdtt.client.testing.FakeAndroidKeyStore
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** Captures the Server tab: deploy form and a deployed server (offline in tests). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerTour {
    @get:Rule val compose = createEmptyComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun settle(rounds: Int = 8) = repeat(rounds) {
        Thread.sleep(120); ShadowLooper.idleMainLooper(); compose.mainClock.advanceTimeBy(160)
    }

    private fun shot(dir: String, name: String) = captureScreenRoboImage("build/outputs/roborazzi/server/$dir/$name.png")

    @OptIn(ExperimentalTestApi::class)
    private fun tour(dir: String) {
        FakeAndroidKeyStore.install()
        val store = OwnServerStore(ctx)
        runBlocking { store.all().forEach { store.delete(it.id) } }
        // User mode first: three tabs.
        runBlocking { com.wdtt.client.lite.LiteSettings(ctx).saveAdminMode(false) }
        compose.mainClock.autoAdvance = false
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        settle(10)
        shot(dir, "00_user_home")
        compose.onNodeWithContentDescription("Добавить ключ").performClick()
        settle(12)
        shot(dir, "00b_user_add")
        androidx.test.espresso.Espresso.pressBack()
        settle(8)
        androidx.test.espresso.Espresso.pressBack()
        settle(8)
        compose.onNodeWithText("Обход").performClick()
        settle(14)
        shot(dir, "00c_user_bypass")
        compose.onNodeWithText("Настройки").performClick()
        settle(10)
        compose.onAllNodesWithText("Оформление".uppercase())[0].performTouchInput { swipeUp(); swipeUp(); swipeUp() }
        settle(10)
        shot(dir, "00d_user_settings_bottom")
        scenario.close()
        // Admin mode: every tab.
        runBlocking { com.wdtt.client.lite.LiteSettings(ctx).saveAdminMode(true) }
        ActivityScenario.launch(MainActivity::class.java)
        settle(10)
        compose.onNodeWithText("Сервер").performClick()
        settle(10)
        shot(dir, "01_form")
        compose.onAllNodesWithText("Начальный порт")[0].performTouchInput { swipeUp() }
        settle(6)
        shot(dir, "02_form_bottom")

        runBlocking {
            store.save(OwnServer(name = "Нидерланды", host = "203.0.113.10", sshPassword = "x",
                adminToken = "t", adminCertPin = "sha256/AAAA", vkHash = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789,ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210", deployedAt = System.currentTimeMillis()))
        }
        settle(30)
        shot(dir, "03_clients")
        compose.onNodeWithText("Добавить клиента").performClick()
        settle(10)
        shot(dir, "04_new_client")
        compose.onNodeWithText("Отмена").performClick()
        settle(8)
        compose.onNodeWithText("Звонки и WARP").performClick()
        settle(20)
        shot(dir, "05_setup")
        compose.onAllNodesWithText("ЗВОНКИ VK")[0].performTouchInput { swipeUp() }
        settle(10)
        shot(dir, "06_setup_bottom")
        compose.onNodeWithText("Данные").performClick()
        settle(10)
        shot(dir, "07_server")
    }

    @Test @Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
    fun light() = tour("light")

    @Test @Config(sdk = [35], qualifiers = "w360dp-h740dp-night-xhdpi")
    fun darkSmall() = tour("dark_360")
}
