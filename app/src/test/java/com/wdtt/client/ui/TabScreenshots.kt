package com.wdtt.client.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.wdtt.client.SettingsStore
import com.wdtt.client.ui.theme.ArdttTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Renders whole tabs to PNG (build/outputs/roborazzi) to review the 2.2.23 style. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h900dp-xxhdpi")
class TabScreenshots {
    @get:Rule val compose = createComposeRule()

    private fun shot(name: String, arc: Boolean = false, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = "dark") {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                    Box(Modifier.fillMaxSize()) {
                        com.wdtt.client.ui.components.layout.ArdttBackdrop(arc = arc)
                        content()
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1500)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/tab_$name.png")
    }

    @Test fun settings() = shot("settings") { com.wdtt.client.ui.home.SettingsScreen() }
    @Test fun apps() = shot("apps") { com.wdtt.client.ui.apps.AppsScreen(SettingsStore(LocalContext.current)) }
    @Test fun profiles() = shot("profiles") { com.wdtt.client.ui.profiles.ProfilesScreen(SettingsStore(LocalContext.current)) }
    @Test fun server() = shot("server") { com.wdtt.client.ui.server.ServerScreen() }
    @Test fun home() = shot("home", arc = true) {
        com.wdtt.client.ui.home.HomeScreen(SettingsStore(LocalContext.current), onOpenProfiles = {})
    }
}
