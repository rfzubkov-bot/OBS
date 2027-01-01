package com.wdtt.client.ui

import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedContent
import kotlinx.coroutines.launch
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import com.wdtt.client.ui.components.surface.glassBackdropSource
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.wdtt.client.SettingsStore
import com.wdtt.client.ui.components.layout.ArdttNavItem
import com.wdtt.client.ui.components.layout.ArdttNavigationBar

internal object Routes {
    const val HOME = "tunnel"
    const val PROFILES = "profiles"
    const val APPS = "exceptions"
    const val SERVER = "servers"
    const val SETTINGS = "settings"
}

@Composable
fun AppRoot(settingsStore: SettingsStore) {
    var route by rememberSaveable { mutableStateOf(Routes.HOME) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val update by com.wdtt.client.lite.AppUpdate.available.collectAsState()
    val updateScope = androidx.compose.runtime.rememberCoroutineScope()
    // 2.2.45: и при возврате в приложение, не только при создании экрана.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_START) {
        updateScope.launch {
            com.wdtt.client.lite.AppUpdate.checkIfDue(context)
            com.wdtt.client.lite.AppUpdate.autoInstall(context)
        }
    }
    val lite = androidx.compose.runtime.remember { com.wdtt.client.lite.LiteSettings(context) }
    val glassOn by lite.liquidGlass.collectAsState(true)
    // 2.2.68: слой стекла один на всё время. В 2.2.66 он пересоздавался при уходе в фон, и после
    // возврата стекло рисовало освобождённый слой — экран становился серым.
    val glassLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val backdrop = androidx.compose.runtime.remember(glassLayer) { com.wdtt.client.ui.components.surface.GlassBackdrop(glassLayer) }
        .takeIf { glassOn && com.wdtt.client.ui.components.surface.LiquidGlass.supported }
    val hapticsOn by lite.haptics.collectAsState(true)
    val magnetOn by lite.magnet.collectAsState(true)
    val appHaptics = com.wdtt.client.ui.motion.rememberAppHaptics(hapticsOn)
    val glassTransparency by lite.glassTransparency.collectAsState(com.wdtt.client.lite.LiteSettings.DEFAULT_GLASS_TRANSPARENCY)
    backdrop?.transparency = glassTransparency
    // The glass rim takes the colour of the power level, like the connect button;
    // only the maximum level keeps the rainbow.
    val power by lite.powerLevel.collectAsState(com.wdtt.client.lite.PowerLevel.Default)
    val rimTarget = com.wdtt.client.ui.home.levelColors(
        if (power == com.wdtt.client.lite.PowerLevel.Maximum) com.wdtt.client.lite.PowerLevel.Balanced else power,
    ).accent
    val rimColor by androidx.compose.animation.animateColorAsState(rimTarget, label = "rim")
    backdrop?.rim = if (power == com.wdtt.client.lite.PowerLevel.Maximum) null else rimColor
    // User mode: start screen, adding a key, settings. Admin mode (a swipe on the
    // updates block in settings): every tab.
    val admin by lite.adminMode.collectAsState(false)
    val items = if (admin) listOf(
        // Tab icons; the motions follow the routes (key turn, folder lift,
        // filter slide, gear half turn).
        ArdttNavItem(Routes.HOME, "Главная", Icons.Outlined.VpnKey),
        ArdttNavItem(Routes.PROFILES, "Профили", Icons.Outlined.Folder),
        ArdttNavItem(Routes.APPS, "Обход", Icons.Outlined.FilterList),
        ArdttNavItem(Routes.SERVER, "Сервер", Icons.Outlined.Dns),
        ArdttNavItem(Routes.SETTINGS, "Настройки", Icons.Outlined.Settings, dot = update != null),
    ) else listOf(
        // 2.2.71: у пользователя 4 вкладки — профили тоже вкладка (ключи, режимы, журнал).
        ArdttNavItem(Routes.HOME, "Главная", Icons.Outlined.VpnKey),
        ArdttNavItem(Routes.PROFILES, "Профили", Icons.Outlined.Folder),
        ArdttNavItem(Routes.APPS, "Обход", Icons.Outlined.FilterList),
        ArdttNavItem(Routes.SETTINGS, "Настройки", Icons.Outlined.Settings, dot = update != null),
    )
    val pageRoutes = items.map { it.route }
    // In user mode the profiles screen opens from the home «+» and is not a tab.
    androidx.compose.runtime.LaunchedEffect(admin) {
        if (items.none { it.route == route } && route != Routes.PROFILES) route = Routes.HOME
    }
    androidx.activity.compose.BackHandler(enabled = !admin && route == Routes.PROFILES) { route = Routes.HOME }
    // A link or file opened from another app is imported on the profiles tab.
    val incoming by com.wdtt.client.MainActivity.pendingFileUri
    androidx.compose.runtime.LaunchedEffect(incoming) { if (incoming != null) route = Routes.PROFILES }
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.material3.LocalContentColor provides androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
    ) {
    androidx.compose.runtime.CompositionLocalProvider(
        com.wdtt.client.ui.components.surface.LocalGlassBackdrop provides backdrop,
        com.wdtt.client.ui.motion.LocalAppHaptics provides appHaptics,
        com.wdtt.client.ui.motion.LocalMagnetEnabled provides magnetOn,
        androidx.compose.ui.platform.LocalHapticFeedback provides androidx.compose.runtime.remember(appHaptics) { com.wdtt.client.ui.motion.SettingAwareHapticFeedback(appHaptics) },
    ) {
    Box(Modifier.fillMaxSize()) {
        // Everything under the tab bar is recorded once per frame for the glass to refract.
        Box(Modifier.fillMaxSize().glassBackdropSource(backdrop)) {
        // 2.2.71: ровный светло-серый фон минимализма вместо дуги.
        Box(Modifier.fillMaxSize().background(com.wdtt.client.ui.minimal.Mini.palette().bg))
        // 2.2.71: вкладки листаются свайпом влево-вправо, как и нажатием в нижней панели.
        val pagerState = androidx.compose.foundation.pager.rememberPagerState(
            initialPage = pageRoutes.indexOf(route).coerceAtLeast(0),
        ) { pageRoutes.size }
        androidx.compose.runtime.LaunchedEffect(route, pageRoutes) {
            val i = pageRoutes.indexOf(route)
            if (i >= 0 && i != pagerState.currentPage) pagerState.animateScrollToPage(i)
        }
        androidx.compose.runtime.LaunchedEffect(pagerState.settledPage, pageRoutes) {
            val r = pageRoutes.getOrNull(pagerState.settledPage)
            if (r != null && route in pageRoutes && r != route) route = r
        }
        val screen: @Composable (String) -> Unit = { current ->
            when (current) {
                Routes.HOME -> com.wdtt.client.ui.home.HomeScreen(
                    settingsStore = settingsStore,
                    onOpenProfiles = { route = Routes.PROFILES },
                    onAddProfile = {
                        com.wdtt.client.ui.profiles.ProfilesUi.openAdd.value = true
                        route = Routes.PROFILES
                    },
                )
                Routes.PROFILES -> com.wdtt.client.ui.profiles.ProfilesScreen(settingsStore)
                Routes.SETTINGS -> com.wdtt.client.ui.home.SettingsScreen()
                Routes.SERVER -> com.wdtt.client.ui.server.ServerScreen()
                else -> com.wdtt.client.ui.apps.AppsScreen(settingsStore)
            }
        }
        androidx.compose.foundation.pager.HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            key = { pageRoutes[it] },
            // 3.0.7: все вкладки собраны заранее и не разбираются — иначе при переходе
            // соседняя вкладка строилась прямо во время движения, и оно дёргалось.
            beyondViewportPageCount = pageRoutes.size,
            // Поверх открыты профили (режим пользователя) — вкладки под ними не листаются.
            userScrollEnabled = route in pageRoutes,
        ) { page ->
            // Сворачиваем плитки, когда вкладка уже уехала с экрана.
            androidx.compose.runtime.CompositionLocalProvider(LocalTabShown provides (pagerState.settledPage == page)) {
                screen(pageRoutes[page])
            }
        }
        // В режиме пользователя профили — не вкладка: открываются поверх (из «+» и «Профили»).
        androidx.compose.animation.AnimatedVisibility(
            visible = route !in pageRoutes,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize().background(com.wdtt.client.ui.minimal.Mini.palette().bg)) { screen(Routes.PROFILES) }
        }
        }
        // 2.2.18: «Статистика» — из плитки трафика и из настроек.
        val statsOpen by com.wdtt.client.ui.home.TrafficStatsUi.open.collectAsState()
        if (statsOpen) com.wdtt.client.ui.home.TrafficStatsSheet(onDismiss = { com.wdtt.client.ui.home.TrafficStatsUi.open.value = false })
        // New app version: a card on the home screen for every user.
        if (route == Routes.HOME) {
            com.wdtt.client.ui.home.UpdateBanner(modifier = Modifier.align(Alignment.TopCenter))
            // 2.2.63: система закрывала OBS — что разрешить на этой марке.
            com.wdtt.client.ui.home.BackgroundBanner(modifier = Modifier.align(Alignment.TopCenter))
            // Сбои за сутки — что случилось и как исправить.
            com.wdtt.client.ui.home.FailuresBanner(onOpenProfiles = { route = Routes.PROFILES }, modifier = Modifier.align(Alignment.TopCenter))
        }
        com.wdtt.client.ui.minimal.MNavBar(
            items = items,
            selectedRoute = if (route in pageRoutes) route else Routes.HOME,
            onSelect = { route = it },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        // Winter season (27 Nov – 10 Jan): snow and the sleigh while connected.
        androidx.compose.runtime.LaunchedEffect(Unit) { com.wdtt.client.ui.winter.Winter.load(context) }
        val winterOn by com.wdtt.client.ui.winter.Winter.enabledState
        val connected by com.wdtt.client.TunnelManager.running.collectAsState()
        if (com.wdtt.client.ui.winter.Winter.inSeason()) {
            com.wdtt.client.ui.winter.WinterOverlay(visible = connected && winterOn, modifier = Modifier.fillMaxSize())
        }
    }
    }
}
}
