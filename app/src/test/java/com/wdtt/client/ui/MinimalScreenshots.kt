package com.wdtt.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.wdtt.client.PingHistory
import com.wdtt.client.SettingsStore
import com.wdtt.client.StreamInfo
import com.wdtt.client.servers.ObsDevice
import com.wdtt.client.servers.ObsKey
import com.wdtt.client.ui.components.layout.ArdttNavItem
import com.wdtt.client.ui.home.HomeScreen
import com.wdtt.client.ui.home.NetTimeCard
import com.wdtt.client.ui.minimal.MNavBar
import com.wdtt.client.ui.minimal.Mini
import com.wdtt.client.ui.server.KeysSummary
import com.wdtt.client.ui.theme.ArdttTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 2.2.71: снимки минималистичного оформления (build/outputs/roborazzi/mini_*.png). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h1600dp-xxhdpi")
class MinimalScreenshots {
    @get:Rule val compose = createComposeRule()

    @Test fun streamInfoParse() {
        val s = StreamInfo.parse("Активных: 16 | Трафик: 1.00 МБ | ↓0.80 МБ / ↑0.20 МБ | Пинг: 94 мс | TCP: 9 | UDP: 7 | Потери: 0.4%")
        assertEquals(StreamInfo(9, 7, 0.4, true), s)
        assertEquals(false, StreamInfo.parse("Активных: 16 | Трафик: 1.00 МБ").known)
        assertEquals(StreamInfo(18, 18, 6.2, true, direct = 4), StreamInfo.parse("Активных: 40 | TCP: 18 | UDP: 18 | Прямых: 4 | Потери: 6.2%"))
    }

    @Config(sdk = [35], qualifiers = "w400dp-h860dp-xxhdpi")
    @Test fun home() {
        PingHistory.clear()
        listOf(80L, 95, 70, 120, 88, 94, 101, 77, 90, 94).forEach { PingHistory.add(it) }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = "light") {
                val ctx = LocalContext.current
                Box(Modifier.fillMaxSize().background(Mini.palette().bg)) {
                    HomeScreen(settingsStore = SettingsStore(ctx), onOpenProfiles = {})
                    MNavBar(navItems(), "home", {}, Modifier.align(androidx.compose.ui.Alignment.BottomCenter))
                }
            }
        }
        compose.mainClock.advanceTimeBy(2000)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/mini_home.png")
    }

    @Test fun netCardOpen() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = "light") {
                Column(Modifier.fillMaxWidth().background(Mini.palette().bg).padding(16.dp)) {
                    NetTimeCard(
                        connected = true, sinceMs = System.currentTimeMillis() - 3_723_000, downMb = 600.0, upMb = 61.0,
                        streams = StreamInfo(9, 7, 0.4, true),
                        pings = (1..60).map { com.wdtt.client.PingPoint(1_767_000_000_000L + it * 30_000L, 60L + (it * 37 % 70)) },
                        planned = 18, onDetails = {}, onStats = {},
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Время в сети", substring = true, ignoreCase = true).performClick()
        compose.mainClock.advanceTimeBy(1500)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/mini_netcard_open.png")
    }

    @Test fun tileDialog() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = "light") {
                com.wdtt.client.ui.server.TileDialog(
                    "Обновились: 2 из 3",
                    listOf("Рудаков С. · SM-S942B" to "старая версия 3.0.6", "Мой ключ · V2339" to "обновлено, 3.0.7", "Назаров С. · 23049PCD8G" to "обновлено, 3.0.7"),
                    onDismiss = {}, onReset = {}, initialOpen = 0,
                    details = {
                        com.wdtt.client.ui.server.dropDetails(
                            "сбоев связи: 2 · в белых списках 12 мин · без связи 3 мин · обрывов 4",
                            com.wdtt.client.lite.ReportDigest.Device(
                                "2026-12-31 10:00", "3.0.7",
                                com.wdtt.client.lite.ReportDigest.causes(listOf("2026/12/31 10:00:00.000 [СБОЙ СВЯЗИ] обрыв · network is unreachable"), "samsung"),
                                false, listOf("10:00 обрыв · длительность 1 мин · итог: связь есть · сеть: мобильная · белые списки: да"),
                            ),
                            loaded = true, failed = false,
                        )
                    },
                )
            }
        }
        compose.mainClock.advanceTimeBy(1500)
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/outputs/roborazzi/tile_dialog.png")
    }

    @Test fun serverSummary() {
        val dev = { streams: Int, report: String -> ObsDevice("d$streams", "Samsung", "2.2.70", streams > 0, 0, 0, 0, streams = streams, report = report, reportAt = 1L) }
        val keys = listOf(
            ObsKey("p1", "Мой ключ", "", 2, listOf("d18"), 0, false, 3_000_000_000, 400_000_000, 1, devices = listOf(dev(18, "сбоев связи: 0 · обрывов 0"))),
            ObsKey("p2", "Рудаков С.", "", 3, listOf("d9"), 0, false, 2_000_000_000, 200_000_000, 1, devices = listOf(dev(9, "сбоев связи: 22 · обрывов 35"))),
            ObsKey("p3", "Назаров С.", "", 1, listOf("d0"), 0, false, 900_000_000, 90_000_000, 0, devices = listOf(dev(0, "сбоев связи: 12 · обрывов 11"))),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = "light") {
                Column(Modifier.fillMaxWidth().background(Mini.palette().bg).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    KeysSummary(keys, serverInfo())
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/mini_server_summary.png")
    }

    @Test fun profileControls() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme(themeMode = "light") {
                val ctx = LocalContext.current
                Column(Modifier.fillMaxWidth().background(Mini.palette().bg).padding(16.dp)) {
                    com.wdtt.client.ui.profiles.ProfileControls(SettingsStore(ctx), null)
                }
            }
        }
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("Настройки подключения").performClick()
        compose.mainClock.advanceTimeBy(800)
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/mini_profile_controls.png")
    }

    private fun serverInfo() = com.wdtt.client.servers.ServerInfo(
        version = "2.2.71", hostname = "h", os = "Linux", kernel = "6", cpuModel = "x", cpuCores = 2, cpuPercent = 37.0,
        load = "0.5", memTotal = 2_000_000_000, memAvailable = 900_000_000, diskTotal = 40_000_000_000, diskFree = 28_000_000_000,
        systemUptime = 0, serviceUptime = 0, nat = "", activeConns = 27, totalConns = 0, onlineDevices = 2,
        bytesUp = 2_000_000_000, bytesDown = 9_000_000_000, keysTotal = 3, keysActive = 2, dtlsPort = 0, rawPort = 0, diagKey = "",
        monthUp = 1_000_000_000, monthDown = 5_000_000_000,
    )

    private fun navItems() = listOf(
        ArdttNavItem("home", "Главная", Icons.Outlined.VpnKey),
        ArdttNavItem("profiles", "Профили", Icons.Outlined.Folder),
        ArdttNavItem("apps", "Обход", Icons.Outlined.FilterList),
        ArdttNavItem("server", "Сервер", Icons.Outlined.Dns),
        ArdttNavItem("settings", "Настройки", Icons.Outlined.Settings, dot = true),
    )
}
