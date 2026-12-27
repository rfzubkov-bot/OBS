package com.wdtt.client.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.lite.RawLog
import com.wdtt.client.ui.home.LogsSheet
import com.wdtt.client.ui.profiles.ProfileSheet
import com.wdtt.client.ui.theme.ArdttTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Profile and log sheets rendered for visual review. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h1100dp-xxhdpi")
class SheetScreenshots {
    @get:Rule val compose = createComposeRule()

    private val profile = ConnectionProfile(
        id = "p1", name = "111", peer = "203.0.113.10:56000",
        vkHashes = "abcDEF123", workersPerHash = 18, listenPort = 9000, password = "secret-pass",
    )

    @Test fun profileSheetDark() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme("dark") {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ProfileSheet(profile = profile, isActive = true, ping = 0L, onDismiss = {}, onOtherProfiles = {})
                }
            }
        }
        compose.mainClock.advanceTimeBy(2000)
        captureScreenRoboImage("build/outputs/roborazzi/sheet_profile.png")
    }

    @Test fun logsSheetDark() {
        RawLog.clear()
        RawLog.marker("запуск клиента: режим rawtun, потоков 18")
        listOf(
            "2026/11/20 23:35:01.118 [Основной] Хешей=1, Потоков=18",
            "2026/11/20 23:35:01.120 [СЕТЬ] Режим: VPN (raw-IP, без WireGuard)",
            "2026/11/20 23:35:01.402 [СЕТЬ] DNS доступен: Яндекс DNS [OK: 77.88.8.8, 77.88.8.1]",
            "2026/11/20 23:35:01.403 [СЕТЬ] Маскировка: Аудиозвонок (OPUS)",
            "2026/11/20 23:35:01.404 [СЕТЬ] TURN: TCP",
            "2026/11/20 23:35:01.405 [КЛИЕНТ] Режим VK: vkcalls",
            "2026/11/20 23:35:01.406 [WRAP] Ключ выведен из пароля, режим RTP AEAD активен",
            "2026/11/20 23:35:02.911 [ВК] Учетные данные проверены ✓",
            "2026/11/20 23:35:03.507 [ВОРКЕР #1] Ошибка: FATAL_AUTH: неверный пароль подключения",
        ).forEach { RawLog.add(it) }
        RawLog.marker("приложение остановило туннель: Неверный пароль подключения. Воркеры остановлены.")
        RawLog.marker("клиент завершился, код 0")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme("dark") {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    LogsSheet(onDismiss = {})
                }
            }
        }
        compose.mainClock.advanceTimeBy(2000)
        captureScreenRoboImage("build/outputs/roborazzi/sheet_logs.png")
    }

    private fun sheet(name: String, before: () -> Unit = {}, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ArdttTheme("dark") {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
        compose.mainClock.advanceTimeBy(2000)
        before()
        compose.mainClock.advanceTimeBy(500)
        captureScreenRoboImage("build/outputs/roborazzi/$name.png")
    }

    private fun fillCharts() {
        com.wdtt.client.lite.LinkHistory.clear()
        val now = System.currentTimeMillis()
        var down = 0.0
        for (i in 0..60) {
            val wave = kotlin.math.sin(i / 6.0)
            down += 12 + 10 * wave
            com.wdtt.client.lite.LinkHistory.onStats(now - (60 - i) * 10_000L, down, down / 9, (140 + 90 * wave).toLong()) { (-98 + 22 * wave).toInt() }
        }
    }

    @Test fun pingCharts() {
        fillCharts()
        sheet("sheet_ping") { com.wdtt.client.ui.home.SessionCardSheet(com.wdtt.client.ui.home.SessionCard.Ping, onDismiss = {}) }
    }

    @Test fun tapOnChartShowsValueAndTime() {
        fillCharts()
        compose.setContent {
            ArdttTheme("dark") {
                androidx.compose.foundation.layout.Column { com.wdtt.client.ui.home.SpeedSection() }
            }
        }
        val withTime = androidx.compose.ui.test.SemanticsMatcher("время и скорость") { node ->
            node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)
                ?.any { Regex("\\d\\d:\\d\\d:\\d\\d · ↓.*Мбит/с").matches(it.text) } == true
        }
        compose.onAllNodes(withTime).assertCountEquals(0)
        compose.onNodeWithContentDescription("График: Скорость").performTouchInput { click(center) }
        compose.onAllNodes(withTime).assertCountEquals(1)
    }

    @Test fun speedChart() {
        fillCharts()
        com.wdtt.client.lite.SessionTracker.onRunning(System.currentTimeMillis() - 3_727_000)
        com.wdtt.client.lite.SessionTracker.onStats(System.currentTimeMillis(), 586.0, 75.0, 0)
        sheet("sheet_speed") { com.wdtt.client.ui.home.TrafficStatsSheet(onDismiss = {}) }
    }

    /** Нажатие на ленту: состояние и промежуток; повторное нажатие убирает. */
    @Test fun tapOnUptimeShowsStateAndTime() {
        val day = java.util.Calendar.getInstance().apply {
            set(2026, 11, 24, 0, 0, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val h = 60 * 60_000L
        val marks = listOf(
            com.wdtt.client.lite.UptimeMark(day + 6 * h, com.wdtt.client.lite.Uptime.Works),
            com.wdtt.client.lite.UptimeMark(day + 11 * h, com.wdtt.client.lite.Uptime.Lists),
            com.wdtt.client.lite.UptimeMark(day + 13 * h + 20 * 60_000, com.wdtt.client.lite.Uptime.Works),
            com.wdtt.client.lite.UptimeMark(day + 18 * h, com.wdtt.client.lite.Uptime.Down),
            com.wdtt.client.lite.UptimeMark(day + 18 * h + 40_000, com.wdtt.client.lite.Uptime.Works),
        )
        sheet("sheet_uptime_tap", before = {
            // С остановленными часами нажатие не доходит до ленты.
            compose.mainClock.autoAdvance = true
            compose.onNodeWithContentDescription("Лента: 24 декабря").performTouchInput { click(center) }
            compose.waitForIdle()
        }) {
            com.wdtt.client.ui.components.surface.ArdttBottomSheet(onDismissRequest = {}) { com.wdtt.client.ui.home.UptimeHistory(marks, day + 22 * h) }
        }
        val shown = { text: String -> compose.onAllNodes(androidx.compose.ui.test.hasText(text)) }
        shown("Белые списки: 11:00–13:20, 2 ч 20 мин").assertCountEquals(1)
        val row = compose.onNodeWithContentDescription("Лента: 24 декабря")
        row.performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.752f, centerY)) }
        shown("Нет связи: 18:00–18:00, 40 с").assertCountEquals(1)
        row.performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.1f, centerY)) }
        shown("VPN отключён: 00:00–06:00, 6 ч 00 мин").assertCountEquals(1)
        row.performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.1f, centerY)) }
        shown("VPN отключён: 00:00–06:00, 6 ч 00 мин").assertCountEquals(0)
    }

    /** Карточка целиком; нажатие на столбик показывает тот день. */
    @Test fun timeCardPicksDay() {
        val h = 60 * 60_000L
        val today = java.util.Calendar.getInstance().apply {
            set(2026, 11, 24, 0, 0, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val marks = (29 downTo 0).flatMap { d ->
            val t = today - d * 24 * h
            listOf(
                com.wdtt.client.lite.UptimeMark(t + 7 * h, com.wdtt.client.lite.Uptime.Works),
                com.wdtt.client.lite.UptimeMark(t + (11 + d % 4) * h, if (d % 5 == 0) com.wdtt.client.lite.Uptime.Lists else com.wdtt.client.lite.Uptime.Down),
                com.wdtt.client.lite.UptimeMark(t + (11 + d % 4) * h + (if (d % 5 == 0) 90 else 6) * 60_000, com.wdtt.client.lite.Uptime.Works),
                com.wdtt.client.lite.UptimeMark(t + (17 + d % 3) * h, com.wdtt.client.lite.Uptime.Off),
            )
        }
        val now = today + 16 * h
        sheet("sheet_time", before = {
            compose.mainClock.autoAdvance = true
            compose.onNodeWithContentDescription("Лента: 24 декабря").assertExists()
            compose.onNodeWithContentDescription("Столбик: 21 декабря").performTouchInput { click(center) }
            compose.waitForIdle()
        }) {
            com.wdtt.client.ui.components.surface.ArdttBottomSheet(onDismissRequest = {}) {
                com.wdtt.client.ui.home.TimeCard(com.wdtt.client.lite.SessionTracker.State(startMs = now - 3_727_000), marks, now)
            }
        }
        compose.onNodeWithContentDescription("Лента: 21 декабря").assertExists()
        compose.onNode(androidx.compose.ui.test.hasText("1:02:07")).assertExists()
        // Сдвиг открывает ранние дни: их столбик появляется и нажимается.
        compose.onNodeWithContentDescription("Столбик: 5 декабря").assertDoesNotExist()
        compose.onNodeWithContentDescription("Время по дням").performTouchInput {
            swipe(androidx.compose.ui.geometry.Offset(width * 0.1f, centerY), androidx.compose.ui.geometry.Offset(width * 0.9f, centerY), 600)
            swipe(androidx.compose.ui.geometry.Offset(width * 0.1f, centerY), androidx.compose.ui.geometry.Offset(width * 0.9f, centerY), 600)
            swipe(androidx.compose.ui.geometry.Offset(width * 0.1f, centerY), androidx.compose.ui.geometry.Offset(width * 0.9f, centerY), 600)
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Время по дням").performScrollToKey(today - 19 * 24 * h)
        compose.onNodeWithContentDescription("Столбик: 5 декабря").performTouchInput { click(center) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Лента: 5 декабря").assertExists()
    }

    /** Трафик по дням: ответ сервера → столбики; нажатие показывает Россию и зарубеж того дня. */
    @Test fun trafficDaysPick() {
        val today = java.util.Calendar.getInstance().apply { set(2026, 11, 26, 14, 0, 0) }.timeInMillis
        val mb = 1024L * 1024
        val json = (0..12).joinToString(",") { d ->
            """{"day":"2026-12-%02d","ru_in":%d,"ru_out":%d,"foreign_in":%d,"foreign_out":%d}"""
                .format(26 - d, (40 + d * 37 % 200) * mb, 6 * mb, (150 + d * 97 % 700) * mb, 21 * mb)
        }
        val days = com.wdtt.client.lite.TrafficStatsClient.parseMe(org.json.JSONObject("""{"days":[$json]}"""), 0L).days
        org.junit.Assert.assertEquals(13, days.size)
        org.junit.Assert.assertEquals(217 * mb, days.getValue("2026-12-26").total)
        org.junit.Assert.assertTrue(com.wdtt.client.lite.TrafficStatsClient.parseMe(org.json.JSONObject("{}"), 0L).days.isEmpty())
        sheet("sheet_traffic_days", before = {
            compose.mainClock.autoAdvance = true
            compose.onNodeWithContentDescription("Столбик: 24 декабря").performTouchInput { click(center) }
            compose.waitForIdle()
        }) {
            com.wdtt.client.ui.components.surface.ArdttBottomSheet(onDismissRequest = {}) { com.wdtt.client.ui.home.TrafficDays(days, today) }
        }
        compose.onNode(androidx.compose.ui.test.hasText("Чт, 24 декабря")).assertExists()
    }

    /** Крупный шрифт телефона: надписи мощности остаются внутри кнопок. */
    @Test fun powerLargeFont() {
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            ArdttTheme("dark") {
                androidx.compose.foundation.layout.Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                    listOf(1f, 1.3f).forEach { scale ->
                        androidx.compose.runtime.CompositionLocalProvider(
                            androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, scale),
                        ) { com.wdtt.client.ui.home.PowerCard(level = com.wdtt.client.lite.PowerLevel.Stable, locked = false, onLevelChange = {}, compact = true) }
                    }
                }
            }
        }
        captureScreenRoboImage("build/outputs/roborazzi/power_font.png")
    }

    @Test fun uptimeHistory() {
        val now = System.currentTimeMillis()
        val h = 60 * 60_000L
        val marks = (9 downTo 0).flatMap { d ->
            val t = now - d * 24 * h - 6 * h
            listOf(
                com.wdtt.client.lite.UptimeMark(t, com.wdtt.client.lite.Uptime.Works),
                com.wdtt.client.lite.UptimeMark(t + 2 * h, com.wdtt.client.lite.Uptime.Down),
                com.wdtt.client.lite.UptimeMark(t + 2 * h + 600_000, if (d % 3 == 0) com.wdtt.client.lite.Uptime.Lists else com.wdtt.client.lite.Uptime.Works),
                com.wdtt.client.lite.UptimeMark(t + 5 * h, com.wdtt.client.lite.Uptime.Off),
            )
        }
        sheet("sheet_uptime") {
            com.wdtt.client.ui.components.surface.ArdttBottomSheet(onDismissRequest = {}) { com.wdtt.client.ui.home.UptimeHistory(marks, now) }
        }
    }

    @Test fun profilePick() = sheet("sheet_pick") {
        com.wdtt.client.ui.home.ProfilePickSheet(
            listOf(profile.copy(name = "Нидерланды"), profile.copy(id = "p2", name = "57")), "p1", {}, {}, {},
        )
    }

    @Test fun addProfile() = sheet("sheet_add") {
        com.wdtt.client.ui.profiles.AddProfileSheet(true, {}, {}, {}, {}, {}, {}, {})
    }

    @Test fun warpDialog() = sheet("sheet_warp") { com.wdtt.client.ui.profiles.WarpDialog(false, {}, {}) }
}
