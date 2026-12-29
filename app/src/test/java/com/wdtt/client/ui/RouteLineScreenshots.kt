package com.wdtt.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.wdtt.client.NotificationFace
import com.wdtt.client.lite.PowerLevel
import com.wdtt.client.ui.home.StatusLine
import com.wdtt.client.ui.home.TunnelUiState
import com.wdtt.client.ui.theme.ArdttTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 2.2.70: строка статуса показывает, чем идёт трафик. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h900dp-xxhdpi")
class RouteLineScreenshots {
    @get:Rule val compose = createComposeRule()

    @Test fun routeTexts() {
        assertEquals("WARP напрямую к Cloudflare", NotificationFace.route(null, false, NotificationFace.VIA_WARP))
        assertEquals("WARP напрямую к Cloudflare", NotificationFace.route(true, false, NotificationFace.VIA_WARP))
        assertEquals("Напрямую по ключу", NotificationFace.route(null, false, NotificationFace.VIA_KEY))
        assertEquals("Через VK Teams", NotificationFace.route(null, false, "VK Teams"))
        assertEquals("Напрямую через сервер", NotificationFace.route(false, true, "VK Teams"))
        assertEquals("Через MAX", NotificationFace.route(true, true, "MAX"))
    }

    @Test fun routeLines() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = "light") {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    listOf(
                        NotificationFace.route(null, false, NotificationFace.VIA_WARP),
                        NotificationFace.route(null, false, "VK Teams"),
                        NotificationFace.route(null, false, "MAX"),
                        NotificationFace.route(null, true, "VK Teams"),
                        NotificationFace.route(null, false, NotificationFace.VIA_KEY),
                    ).forEach { StatusLine(TunnelUiState.On, PowerLevel.Balanced, null, route = it, problem = null) }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1500)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/route_lines.png")
    }
}
