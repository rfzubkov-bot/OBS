package com.wdtt.client.ui

import androidx.compose.foundation.background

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

    private fun shot(name: String, theme: String = "dark", content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = theme) {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().background(com.wdtt.client.ui.minimal.Mini.palette().bg))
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
    @Test fun home() = shot("home") {
        com.wdtt.client.ui.home.HomeScreen(SettingsStore(LocalContext.current), onOpenProfiles = {})
    }
    @Test fun homeLight() = shot("home_light", theme = "light") {
        com.wdtt.client.ui.home.HomeScreen(SettingsStore(LocalContext.current), onOpenProfiles = {})
    }
    /** Неудачная попытка при продолжающемся подключении — не красная. */
    @Test fun homeRetrying() {
        val step = com.wdtt.client.ConnectionStep.DTLS
        com.wdtt.client.TunnelManager.isConnecting.value = true
        com.wdtt.client.TunnelManager.connectionPipeline.value = com.wdtt.client.ConnectionPipelineState(current = step, failed = step, visible = true)
        try {
            shot("home_retrying") {
                com.wdtt.client.ui.home.HomeScreen(SettingsStore(LocalContext.current), onOpenProfiles = {})
            }
        } finally {
            com.wdtt.client.TunnelManager.isConnecting.value = false
            com.wdtt.client.TunnelManager.connectionPipeline.value = com.wdtt.client.ConnectionPipelineState()
        }
    }
}
