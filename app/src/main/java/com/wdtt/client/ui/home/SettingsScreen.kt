package com.wdtt.client.ui.home

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.clickable
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import kotlin.math.roundToInt
import com.wdtt.client.ui.components.layout.ArdttBottomChrome
import com.wdtt.client.ui.components.layout.ArdttPageHeader
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import com.wdtt.client.lite.AppUpdate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.SubscriptionText
import com.wdtt.client.SettingsStore
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.control.ArdttChoice
import com.wdtt.client.ui.components.control.ArdttChoiceChip
import com.wdtt.client.ui.components.control.ArdttChoiceChipRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Settings tab: theme, expiry warnings
 * (they apply to every profile), connecting on boot, the connection log and the version.
 */
@Composable
fun SettingsScreen() {
    var logsOpen by remember { mutableStateOf(false) }
    var sitesOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    val lite = remember { LiteSettings(context) }
    val settings = remember { SettingsStore(context) }
    val theme by settings.themeMode.collectAsStateWithLifecycle("system")
    val warnEnabled by lite.warnEnabled.collectAsStateWithLifecycle(true)
    val warnDays by lite.warnDays.collectAsStateWithLifecycle(LiteSettings.DEFAULT_WARN_DAYS)
    val onBoot by lite.connectOnBoot.collectAsStateWithLifecycle(false)

    // Blocks settle with their top under the header after a fling (magnet snapping).
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    com.wdtt.client.ui.motion.MagnetSnapTick(listState)
    val snap = com.wdtt.client.ui.motion.rememberMagnetSnapFling(listState)
    com.wdtt.client.ui.components.layout.GlassHeaderPage(
        title = "Настройки",
        scrolled = listState.canScrollBackward,
        backdrop = com.wdtt.client.ui.components.surface.rememberScreenGlass(),
    ) { top ->
        androidx.compose.foundation.lazy.LazyColumn(
            state = listState,
            flingBehavior = snap,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                top = top + 4.dp, bottom = ArdttBottomChrome.navigationReserve() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item {
                val admin by lite.adminMode.collectAsStateWithLifecycle(false)
                Box(Modifier.padding(horizontal = 16.dp)) {
                    Section("Режим") {
                        SwitchLine("Режим администратора", admin) { on ->
                            scope.launch { lite.saveAdminMode(on) }
                        }
                        FoldedHint(
                            if (admin) "Открыты все вкладки: профили, обход, сервер с установкой, клиентами, звонками и WARP."
                            else "Показаны главный экран, обход и настройки.\nРежим администратора открывает установку сервера, клиентов, звонки и WARP."
                        )
                    }
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) { ConnectionSection(settings) }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                Section("Оформление") {
                    ArdttChoiceChipRow(
                        choices = listOf(
                            ArdttChoice("system", "Системная"),
                            ArdttChoice("light", "Светлая"),
                            ArdttChoice("dark", "Тёмная"),
                        ),
                        selected = theme,
                        onSelect = { scope.launch { settings.saveThemeMode(it) } },
                    )
                    val glass by lite.liquidGlass.collectAsStateWithLifecycle(true)
                    val glassSupported = com.wdtt.client.ui.components.surface.LiquidGlass.supported
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Жидкое стекло", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
                        com.wdtt.client.ui.components.control.LiteSwitch(
                            checked = glass && glassSupported,
                            enabled = glassSupported,
                            onCheckedChange = { haptics.toggle(it); scope.launch { lite.saveLiquidGlass(it) } },
                        )
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = glass && glassSupported,
                        enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.expandVertically(),
                        exit = androidx.compose.animation.fadeOut() + androidx.compose.animation.shrinkVertically(),
                    ) {
                        val saved by lite.glassTransparency.collectAsStateWithLifecycle(LiteSettings.DEFAULT_GLASS_TRANSPARENCY)
                        var value by remember { mutableStateOf<Float?>(null) }
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Прозрачность", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                Text(
                                    "${((value ?: saved) * 100).roundToInt()}%",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // Applies live while dragging: the tab bar below changes at once.
                            androidx.compose.material3.Slider(
                                value = value ?: saved,
                                onValueChange = { v -> value = v; scope.launch { lite.saveGlassTransparency(v) } },
                                onValueChangeFinished = { value = null },
                            )
                        }
                    }
                    FoldedHint(
                        when {
                            !glassSupported -> "Эффект доступен на Android 13 и новее."
                            glass -> "Панель навигации отображается в виде стекла."
                            else -> "Панель навигации отображается в стандартном виде."
                        }
                    )
                    val magnet by lite.magnet.collectAsStateWithLifecycle(true)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Магнит", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
                        com.wdtt.client.ui.components.control.LiteSwitch(
                            checked = magnet,
                            onCheckedChange = { haptics.toggle(it); scope.launch { lite.saveMagnet(it) } },
                        )
                    }
                    FoldedHint(
                        if (magnet) "Ползунки, вкладки и списки притягиваются к ближайшему положению."
                        else "Ползунки, вкладки и списки останавливаются без притягивания."
                    )
                    if (com.wdtt.client.ui.winter.Winter.inSeason()) {
                        val winter by com.wdtt.client.ui.winter.Winter.enabledState
                        androidx.compose.runtime.LaunchedEffect(Unit) { com.wdtt.client.ui.winter.Winter.load(context) }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Зимнее оформление", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
                            com.wdtt.client.ui.components.control.LiteSwitch(
                                checked = winter,
                                onCheckedChange = { haptics.toggle(it); com.wdtt.client.ui.winter.Winter.setEnabled(context, it) },
                            )
                        }
                        FoldedHint(
                            if (winter) "До 10 января при подключении идёт снег и пролетает Дед Мороз, в заголовке уведомления — снежинка. Новое уведомление появится при следующем подключении."
                            else "Обычное оформление без снега."
                        )
                    }
                }
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                    // VK account: with it the app creates call links itself.
                    var vkSignedIn by com.wdtt.client.ui.profiles.rememberVkSignedIn()
                    var vkBusy by remember { mutableStateOf(false) }
                    var confirmSignOut by remember { mutableStateOf(false) }
                    var vkNote by remember { mutableStateOf<String?>(null) }
                    Section("Аккаунт VK") {
                        com.wdtt.client.ui.profiles.VkProfileCard(vkSignedIn)
                        Hint(if (vkSignedIn) com.wdtt.client.ui.profiles.VkAccountText.SIGNED_IN else com.wdtt.client.ui.profiles.VkAccountText.SIGNED_OUT)
                        // Жив ли вход (2.2.13): слетел — видно сразу, вход заново одной кнопкой.
                        if (vkSignedIn) {
                            val health by com.wdtt.client.vkauth.VkAccountHealth.health.collectAsStateWithLifecycle()
                            LaunchedEffect(Unit) { com.wdtt.client.vkauth.VkAccountHealth.check() }
                            val broken = health.state == com.wdtt.client.vkauth.VkAccountHealth.State.BROKEN
                            Text(
                                when (health.state) {
                                    com.wdtt.client.vkauth.VkAccountHealth.State.OK ->
                                        "Вход действует · проверено " + whitelistAgo(health.checkedAtMs, System.currentTimeMillis())
                                    com.wdtt.client.vkauth.VkAccountHealth.State.BROKEN -> "Вход слетел: " + health.note.ifBlank { "VK не пускает" }
                                    com.wdtt.client.vkauth.VkAccountHealth.State.UNKNOWN -> health.note.ifBlank { "Проверяю вход…" }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (broken) WhitelistOrange else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (broken) {
                                ArdttButton(
                                    text = "Войти заново",
                                    variant = ArdttButtonVariant.Primary,
                                    busy = vkBusy,
                                    enabled = !vkBusy,
                                    onClick = {
                                        scope.launch {
                                            vkBusy = true
                                            com.wdtt.client.vkauth.VkSession.clear()
                                            com.wdtt.client.vkauth.VkProfiles.clear(context)
                                            val activity = context as? android.app.Activity
                                            com.wdtt.client.vkauth.VkLoginActivity.login(activity ?: context)
                                            vkSignedIn = com.wdtt.client.vkauth.VkSession.hasSessionCookie()
                                            if (vkSignedIn) com.wdtt.client.vkauth.VkAccountHealth.check()
                                            vkBusy = false
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        vkNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        ArdttButton(
                            text = if (vkSignedIn) com.wdtt.client.ui.profiles.VkAccountText.SIGN_OUT else com.wdtt.client.ui.profiles.VkAccountText.SIGN_IN,
                            variant = if (vkSignedIn) ArdttButtonVariant.Outlined else ArdttButtonVariant.Primary,
                            busy = vkBusy,
                            enabled = !vkBusy,
                            onClick = {
                                if (vkSignedIn) { confirmSignOut = true; return@ArdttButton }
                                scope.launch {
                                    vkBusy = true
                                    val activity = context as? android.app.Activity
                                    val r = com.wdtt.client.vkauth.VkLoginActivity.login(activity ?: context)
                                    vkSignedIn = com.wdtt.client.vkauth.VkSession.hasSessionCookie()
                                    if (r.isFailure || !vkSignedIn) {
                                        // Drop a half-made session so the button stays «Войти».
                                        com.wdtt.client.vkauth.VkSession.clear()
                                        vkSignedIn = false
                                        vkNote = com.wdtt.client.ui.profiles.VkAccountText.LOGIN_CANCELLED
                                        haptics.perform(com.wdtt.client.ui.motion.Haptic.Reject)
                                    } else {
                                        vkNote = null
                                        haptics.perform(com.wdtt.client.ui.motion.Haptic.Confirm)
                                    }
                                    vkBusy = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (confirmSignOut) {
                        com.wdtt.client.ui.components.surface.ArdttDialog(
                            title = com.wdtt.client.ui.profiles.VkAccountText.SIGN_OUT_TITLE,
                            onDismissRequest = { confirmSignOut = false },
                            confirmAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Выйти", destructive = true, onClick = {
                                scope.launch {
                                    com.wdtt.client.vkauth.VkSession.clear()
                                    com.wdtt.client.vkauth.VkProfiles.clear(context)
                                    vkSignedIn = false
                                    confirmSignOut = false
                                }
                            }),
                            dismissAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Отмена", onClick = { confirmSignOut = false }),
                        ) {
                            Text(com.wdtt.client.ui.profiles.VkAccountText.SIGN_OUT_BODY, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                    Section("Аккаунт MAX") {
                        FoldedHint("Запасной канал, если VK закроет звонки. Войдите в свой аккаунт MAX — OBS сам создаст группу «OBS», войдёт в звонок и вернёт вас сюда. Данные входа хранятся зашифрованными только на телефоне.")
                        MaxAccountControls()
                    }
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                Section("Подписка") {
                    SwitchLine("Предупреждать об окончании", warnEnabled) { scope.launch { lite.saveWarnEnabled(it) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LiteSettings.WARN_DAY_CHOICES.forEach { d ->
                            ArdttChoiceChip(
                                label = SubscriptionText.days(d.toLong()),
                                selected = d == warnDays,
                                enabled = warnEnabled,
                                onClick = { scope.launch { lite.saveWarnDays(d) } },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Hint(SubscriptionText.warnSentence(warnEnabled, warnDays))
                }
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                Section("Подключение") {
                    SwitchLine("Подключаться при включении устройства", onBoot) { scope.launch { lite.saveConnectOnBoot(it) } }
                    FoldedHint(
                        if (onBoot) "Приложение подключится к активному профилю после включения устройства."
                        else "Приложение не будет подключаться автоматически."
                    )
                    val obsRaw by lite.obsRaw.collectAsStateWithLifecycle(false)
                    val isRunning by com.wdtt.client.TunnelManager.running.collectAsStateWithLifecycle()
                    SwitchLine("Режим RAW", obsRaw) { on ->
                        scope.launch {
                            lite.saveObsRaw(on)
                            if (isRunning) com.wdtt.client.TunnelControl.restart(context)
                        }
                    }
                    FoldedHint(
                        if (obsRaw) "Ключи OBS подключаются в режиме RAW: пакеты идут без WireGuard, меньше нагрузка на телефон. WARP в этом режиме не работает."
                        else "Ключи OBS подключаются через WireGuard. Включите RAW, если соединение медленное или часто рвётся. При переключении VPN переподключится сам."
                    )
                    val sleepMode by lite.sleepMode.collectAsStateWithLifecycle(com.wdtt.client.lite.SleepMode.BALANCED)
                    Text("При выключенном экране", style = MaterialTheme.typography.bodyLarge)
                    ArdttChoiceChipRow(
                        choices = listOf(
                            ArdttChoice(com.wdtt.client.lite.SleepMode.HOLD, "Удержание"),
                            ArdttChoice(com.wdtt.client.lite.SleepMode.BALANCED, "Баланс"),
                            ArdttChoice(com.wdtt.client.lite.SleepMode.SAVING, "Экономия"),
                        ),
                        selected = sleepMode,
                        onSelect = { scope.launch { lite.saveSleepMode(it) } },
                    )
                    FoldedHint(
                        when (sleepMode) {
                            com.wdtt.client.lite.SleepMode.HOLD -> "Все потоки работают и проверяют связь как при включённом экране. Соединение держится лучше всего, если телефон замораживает VPN ночью, но батарея расходуется быстрее."
                            com.wdtt.client.lite.SleepMode.SAVING -> "Через 2 минуты простоя остаются 9 потоков, телефону разрешено засыпать. Сообщения при выключенном экране могут приходить с задержкой."
                            else -> "Связь проверяется реже, через 5 минут простоя остаются 9 потоков. Подходит большинству."
                        }
                    )
                    val weakPause by lite.pauseOnWeak.collectAsStateWithLifecycle(true)
                    // The network type (EDGE / 3G / LTE / 5G) needs READ_PHONE_STATE; without it
                    // the pause relies on Android's speed estimate, which is less reliable.
                    var phoneStateOk by remember { mutableStateOf(com.wdtt.client.lite.WeakNetworkPermission.granted(context)) }
                    val phoneStateAsk = androidx.activity.compose.rememberLauncherForActivityResult(
                        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
                    ) { phoneStateOk = it }
                    SwitchLine("Пауза при слабой сети", weakPause) { on ->
                        scope.launch { lite.savePauseOnWeak(on) }
                        if (on && !phoneStateOk) phoneStateAsk.launch(android.Manifest.permission.READ_PHONE_STATE)
                    }
                    FoldedHint(
                        when {
                            !weakPause -> "VPN пытается работать и на EDGE/2G, хотя на такой скорости почти ничего не открывается."
                            phoneStateOk -> "На EDGE и 2G VPN встаёт на паузу и не тратит батарею. Как только появится 3G, 4G, 5G или Wi-Fi, он подключится сам."
                            else -> "На EDGE и 2G VPN встаёт на паузу. Без доступа к типу сети OBS судит по скорости и может ошибаться — разрешите доступ, нажав на переключатель ещё раз."
                        }
                    )
                    TrustedWifiSettings(lite)
                    val notifOn by lite.connectionNotification.collectAsStateWithLifecycle(true)
                    SwitchLine("Уведомление о подключении", notifOn) { on -> scope.launch { lite.saveConnectionNotification(on) } }
                    FoldedHint(
                        if (notifOn) "В шторке видно состояние, скорость и кнопка «Отключить»."
                        else "Android всё равно держит уведомление работающего VPN, но оно будет пустым и беззвучным: без состояния, кнопки и значка на экране блокировки."
                    )
                }
                }
            }
            item {
                // A horizontal swipe across the updates block switches the admin mode.
                val admin by lite.adminMode.collectAsStateWithLifecycle(false)
                var drag by remember { mutableStateOf(0f) }
                Box(
                    Modifier.padding(horizontal = 16.dp).pointerInput(admin) {
                        detectHorizontalDragGestures(
                            onDragStart = { drag = 0f },
                            onDragEnd = {
                                if (kotlin.math.abs(drag) > 220.dp.toPx()) {
                                    val on = !admin
                                    scope.launch { lite.saveAdminMode(on) }
                                    haptics.perform(com.wdtt.client.ui.motion.Haptic.Confirm)
                                    android.widget.Toast.makeText(
                                        context,
                                        if (on) "Режим администратора включён" else "Режим пользователя",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }
                                drag = 0f
                            },
                        ) { _, amount -> drag += amount }
                    },
                ) {
                UpdateSection(admin)
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                ArdttButton(
                    text = "Журнал подключения",
                    variant = ArdttButtonVariant.Tonal,
                    onClick = { logsOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                )
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                ArdttButton(
                    text = "Проверка сайтов",
                    variant = ArdttButtonVariant.Tonal,
                    onClick = { sitesOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                )
                }
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp)) {
                ArdttButton(
                    text = "Статистика трафика",
                    variant = ArdttButtonVariant.Tonal,
                    onClick = { TrafficStatsUi.open.value = true },
                    modifier = Modifier.fillMaxWidth(),
                )
                }
            }
        }
    }
    if (logsOpen) LogsSheet(onDismiss = { logsOpen = false })
    if (sitesOpen) SiteCheckSheet(onDismiss = { sitesOpen = false })
}

/** Version, check for a newer GitHub release, download with progress, install. */
@Composable
private fun UpdateSection(admin: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    val installed = remember { AppUpdate.installedVersion(context) }
    var check by remember { mutableStateOf<AppUpdate.Check?>(null) }
    var checking by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var needsPermission by remember { mutableStateOf(false) }

    fun runCheck(force: Boolean) {
        if (checking) return
        checking = true
        error = null
        scope.launch {
            check = AppUpdate.check(context, if (force) "кнопка" else "настройки", force)
            checking = false
        }
    }
    // 2.2.17: экран настроек в сеть не ходит — показывает итог проверки при открытии приложения.
    LaunchedEffect(Unit) { check = AppUpdate.lastResult() }

    // Coming back from the permission screen: continue only if it was granted.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && needsPermission && AppUpdate.canInstall(context)) needsPermission = false
        }
        lifecycle.lifecycle.addObserver(obs)
        onDispose { lifecycle.lifecycle.removeObserver(obs) }
    }

    fun startDownload(release: AppUpdate.Release) {
        if (!AppUpdate.canInstall(context)) {
            needsPermission = true
            return
        }
        error = null
        progress = 0f
        scope.launch {
            AppUpdate.download(context, release).collect { d ->
                when (d) {
                    is AppUpdate.Download.Progress -> progress = d.fraction
                    is AppUpdate.Download.Done -> {
                        progress = null
                        haptics.perform(com.wdtt.client.ui.motion.Haptic.Confirm)
                        // Through the system installer session: OBS becomes the installer of the
                        // app, so the next updates install by themselves (Android 12+).
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching { com.wdtt.client.lite.AppUpdateWorker.installSilently(context, d.file, release.version) }
                        }.onFailure { AppUpdate.install(context, d.file) }
                    }
                    is AppUpdate.Download.Error -> {
                        progress = null
                        error = d.message
                        haptics.perform(com.wdtt.client.ui.motion.Haptic.Reject)
                    }
                }
            }
        }
    }

    Section(if (admin) "Обновления · режим администратора" else "Обновления") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Установлена версия", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text(installed, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
        }
        val c = check
        val status = when {
            checking -> "Проверка обновлений…"
            c is AppUpdate.Check.Available -> "Доступна версия ${c.release.version}."
            c is AppUpdate.Check.UpToDate -> "Установлена последняя версия."
            c is AppUpdate.Check.Failed -> "Не удалось проверить обновления."
            else -> ""
        }
        if (status.isNotEmpty()) Hint(status)
        if (c is AppUpdate.Check.Available && c.release.notes.isNotBlank()) {
            Text(
                c.release.notes.lines().filter { it.isNotBlank() }.take(6).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        progress?.let {
            androidx.compose.material3.LinearProgressIndicator(
                progress = { it },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(6.dp)),
            )
        }
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ToneColors.Critical) }
        if (needsPermission) {
            Hint("Для установки обновления требуется разрешение на установку приложений.")
            ArdttButton(
                text = "Открыть разрешение",
                variant = ArdttButtonVariant.Outlined,
                onClick = { AppUpdate.openInstallPermission(context) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        when {
            c is AppUpdate.Check.Available -> ArdttButton(
                text = "Скачать и установить",
                busy = progress != null,
                enabled = progress == null && !needsPermission,
                onClick = { startDownload(c.release) },
                modifier = Modifier.fillMaxWidth(),
            )
            else -> ArdttButton(
                text = "Проверить обновления",
                variant = ArdttButtonVariant.Outlined,
                busy = checking,
                enabled = !checking,
                onClick = { runCheck(force = true) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.outline,
        )
        content()
    }
}

@Composable
internal fun SwitchLine(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.weight(1f),
        )
        com.wdtt.client.ui.components.control.LiteSwitch(checked = checked, onCheckedChange = { haptics.toggle(it); onChange(it) })
    }
}

/** Описание настройки: свёрнуто, раскрывается по нажатию (п. 16). */
@Composable
internal fun FoldedHint(text: String) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Column {
        Row(
            Modifier
                .heightIn(min = 36.dp)
                .clickable(role = androidx.compose.ui.semantics.Role.Button) { open = !open },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (open) "Скрыть описание" else "Описание",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        androidx.compose.animation.AnimatedVisibility(open) { Hint(text) }
    }
}

@Composable
internal fun Hint(text: String) {
    // The sentence changes with the switch: the old one fades out, the new one fades in.
    AnimatedContent(text, transitionSpec = { fadeIn(tween(300, 120)) togetherWith fadeOut(tween(200)) }, label = "hint") {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Transport to the VK relay, call masking and DNS inside the VPN. */
@Composable
private fun ConnectionSection(settings: SettingsStore) {
    val scope = rememberCoroutineScope()
    val transport by settings.turnTransport.collectAsStateWithLifecycle(SettingsStore.TURN_TRANSPORT_MIXED)
    val obfs by settings.obfsMode.collectAsStateWithLifecycle("unified")
    val dns by settings.vpnDns.collectAsStateWithLifecycle("server")
    val dnsCustom by settings.vpnDnsCustom.collectAsStateWithLifecycle("")
    val running by com.wdtt.client.TunnelManager.running.collectAsStateWithLifecycle()
    val ctxApply = androidx.compose.ui.platform.LocalContext.current
    Section("Соединение") {
        Text("Транспорт", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
        ArdttChoiceChipRow(
            choices = listOf(
                ArdttChoice(SettingsStore.TURN_TRANSPORT_TCP, "TCP"),
                ArdttChoice(SettingsStore.TURN_TRANSPORT_UDP, "UDP"),
                ArdttChoice(SettingsStore.TURN_TRANSPORT_MIXED, "TCP+UDP"),
            ),
            selected = SettingsStore.normalizeTurnTransport(transport),
            onSelect = { scope.launch { settings.saveTurnTransport(it); com.wdtt.client.TunnelControl.applyNow(ctxApply, "Транспорт: $it") } },
        )
        FoldedHint(
            "TCP — мобильный интернет, публичный Wi-Fi и сети, где режут UDP. Подключается почти везде, стабильнее.\n" +
                "UDP — домашний Wi-Fi и хорошая мобильная сеть: игры, звонки, видео. Ниже задержка и выше скорость, но в некоторых сетях не подключится.\n" +
                "TCP+UDP — половина потоков через TCP, половина через UDP. Если оператор душит один из протоколов, вторая половина продолжает работать без переключения. Стоит по умолчанию."
        )

        Text("Канал входа", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
        val authMode by settings.vkAuthMode.collectAsStateWithLifecycle(SettingsStore.VK_AUTH_TEAMS)
        val ctx = androidx.compose.ui.platform.LocalContext.current
        var vkSignedIn by remember { mutableStateOf(com.wdtt.client.vkauth.VkSession.hasSessionCookie()) }
        val directMode = authMode.equals(SettingsStore.VK_AUTH_DIRECT, true)
        val teamsMode = authMode.equals(SettingsStore.VK_AUTH_TEAMS, true) || directMode
        val maxMode = authMode.equals(SettingsStore.VK_AUTH_MAX, true)
        ArdttChoiceChipRow(
            choices = listOf(
                ArdttChoice(SettingsStore.VK_AUTH_DIRECT, "Прямой"),
                ArdttChoice(SettingsStore.VK_AUTH_TEAMS, "VK Teams"),
                ArdttChoice(SettingsStore.VK_AUTH_ACCOUNT, "Аккаунт VK"),
                ArdttChoice(SettingsStore.VK_AUTH_MAX, "MAX"),
            ),
            selected = when {
                directMode -> SettingsStore.VK_AUTH_DIRECT
                teamsMode -> SettingsStore.VK_AUTH_TEAMS
                maxMode -> SettingsStore.VK_AUTH_MAX
                else -> SettingsStore.VK_AUTH_ACCOUNT
            },
            onSelect = { scope.launch { settings.saveVkAuthMode(it); com.wdtt.client.TunnelControl.applyNow(ctx, "Канал входа: ${com.wdtt.client.lite.ChannelFallback.name(it)}") } },
        )
        if (maxMode) {
            // 2.2.13: звонки MAX по аккаунту MAX — запасной путь, если VK закроет звонки.
            MaxAccountControls()
        } else if (!vkSignedIn) {
            com.wdtt.client.ui.components.control.ArdttButton(
                text = "Войти в VK",
                variant = com.wdtt.client.ui.components.control.ArdttButtonVariant.Outlined,
                onClick = {
                    scope.launch {
                        com.wdtt.client.vkauth.VkLoginActivity.login((ctx as? android.app.Activity) ?: ctx)
                        vkSignedIn = com.wdtt.client.vkauth.VkSession.hasSessionCookie()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        FoldedHint(
            "Если выбранный канал недоступен, OBS сам перейдёт на следующий: прямой → VK Teams → аккаунт VK → MAX → снова прямой. " +
                "Аккаунт VK и MAX участвуют, только если вы в них вошли. Через 30 минут или при новом выборе OBS снова пробует выбранный канал.\n" +
            when {
                directMode -> "Прямой: без белых списков OBS ходит к серверу напрямую — быстрее, чем через VK. Если прямой путь закрыли, за 2–3 секунды переходит на VK Teams."
                maxMode -> "Звонки MAX по вашему аккаунту MAX: войдите в MAX — OBS сам создаст группу «OBS» и звонит в ней. Нужен на случай, если VK закроет звонки. Данные входа хранятся зашифрованными только на телефоне."
                teamsMode && vkSignedIn -> "Подключение через VK Teams без аккаунта VK и ссылок на звонок. Если VK Teams недоступен, OBS перейдёт на ваш аккаунт VK."
                teamsMode -> "Подключение через VK Teams без аккаунта VK и ссылок на звонок. Вход в аккаунт VK нужен только как запасной путь, если VK Teams будет недоступен."
                vkSignedIn -> "Телефон входит в звонок от вашего аккаунта VK."
                else -> "Нужно войти в аккаунт VK: без этого подключиться не получится."
            }
        )

        // Резервный аккаунт VK (2.1.8): включится сам, если основной заморозят.
        if (vkSignedIn) {
            var backupName by remember { mutableStateOf(com.wdtt.client.vkauth.VkAccounts.backupName(ctx)) }
            var hasBackup by remember { mutableStateOf(com.wdtt.client.vkauth.VkAccounts.hasBackup(ctx)) }
            var backupNote by remember { mutableStateOf<String?>(null) }
            if (!hasBackup) {
                com.wdtt.client.ui.components.control.ArdttButton(
                    text = "Добавить резервный аккаунт VK",
                    variant = com.wdtt.client.ui.components.control.ArdttButtonVariant.Outlined,
                    onClick = {
                        scope.launch {
                            val r = com.wdtt.client.vkauth.VkAccounts.addBackup((ctx as? android.app.Activity) ?: ctx)
                            hasBackup = com.wdtt.client.vkauth.VkAccounts.hasBackup(ctx)
                            backupName = com.wdtt.client.vkauth.VkAccounts.backupName(ctx)
                            backupNote = r.exceptionOrNull()?.message
                            vkSignedIn = com.wdtt.client.vkauth.VkSession.hasSessionCookie()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    "Резервный аккаунт VK: " + backupName.ifBlank { "добавлен" },
                    style = MaterialTheme.typography.bodyMedium,
                )
                androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.wdtt.client.ui.components.control.ArdttButton(
                        text = "Переключиться",
                        variant = com.wdtt.client.ui.components.control.ArdttButtonVariant.Outlined,
                        onClick = {
                            scope.launch {
                                com.wdtt.client.vkauth.VkAccounts.swap(ctx, "вручную")
                                backupName = com.wdtt.client.vkauth.VkAccounts.backupName(ctx)
                                hasBackup = com.wdtt.client.vkauth.VkAccounts.hasBackup(ctx)
                                vkSignedIn = com.wdtt.client.vkauth.VkSession.hasSessionCookie()
                                backupNote = "Аккаунты поменялись местами. Переподключите VPN, если он включён."
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    com.wdtt.client.ui.components.control.ArdttButton(
                        text = "Удалить",
                        variant = com.wdtt.client.ui.components.control.ArdttButtonVariant.Outlined,
                        onClick = {
                            com.wdtt.client.vkauth.VkAccounts.removeBackup(ctx)
                            hasBackup = false; backupName = ""; backupNote = null
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            // Сообщение о действии видно сразу, описание свёрнуто.
            val note = backupNote
            if (note != null) {
                Hint(note)
            } else {
                FoldedHint("Если основной аккаунт VK заморозят или его сессия слетит, OBS сам перейдёт на резервный (не чаще раза в час).")
            }
        }

        Text("Маскировка", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
        ArdttChoiceChipRow(
            choices = listOf(
                ArdttChoice("unified", "Голос+видео"),
                ArdttChoice("audio", "Аудиозвонок"),
                ArdttChoice("video", "Видеозвонок"),
            ),
            selected = SettingsStore.normalizeObfsMode(obfs),
            onSelect = { scope.launch { settings.saveObfsMode(it); com.wdtt.client.TunnelControl.applyNow(ctxApply, "Маскировка: $it") } },
        )
        FoldedHint(
            when (SettingsStore.normalizeObfsMode(obfs)) {
                "video" -> "Трафик выглядит как видеозвонок (H.264): пакеты крупнее, большой поток трафика выглядит естественно."
                "audio" -> "Трафик выглядит как аудиозвонок (OPUS): подходит для переписки и сайтов, меньше лишних байт."
                else -> "Как настоящий звонок с камерой: мелкие пакеты идут голосом (OPUS), крупные — отдельным видеопотоком (H.264), с заголовками и часами WebRTC. Нужен сервер 2.1.9 и новее, со старым сервером — аудиозвонок."
            }
        )

        Text("DNS", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
        val presets = SettingsStore.DNS_PRESETS
        val choices = listOf(ArdttChoice("server", "От сервера"), ArdttChoice("custom", "Свой")) +
            presets.map { ArdttChoice(it.id, it.title) }
        choices.chunked(3).forEach { row ->
            ArdttChoiceChipRow(
                choices = row,
                selected = dns,
                onSelect = { scope.launch { settings.saveVpnDns(it); if (it != "custom") com.wdtt.client.TunnelControl.applyNow(ctxApply, "DNS: $it") } },
            )
        }
        if (dns == "custom") {
            var text by remember { mutableStateOf(dnsCustom) }
            val parsed = SettingsStore.parseIpv4List(text)
            com.wdtt.client.ui.components.control.ArdttTextField(
                value = text,
                onValueChange = { v ->
                    text = v
                    if (SettingsStore.parseIpv4List(v).isNotEmpty()) scope.launch { settings.saveVpnDns("custom", v) }
                },
                label = "Адреса DNS",
                placeholder = "1.1.1.1, 8.8.8.8",
                isError = text.isNotBlank() && parsed.isEmpty(),
            )
        }
        val servers = SettingsStore.dnsServersFor(dns, dnsCustom)
        FoldedHint(
            when {
                dns == "server" -> "Сейчас: DNS, который выдаёт сервер."
                dns == "custom" && servers.isEmpty() -> "Введите IPv4-адреса через запятую. Пока адресов нет, используется DNS сервера."
                else -> "Сейчас: ${servers.joinToString(", ")}, запросы идут через VPN."
            } + if (running && dns == "custom") " Свои адреса применятся после переподключения." else ""
        )
        FoldedHint(SettingsStore.dnsGuide("От сервера — ничего настраивать не нужно, подходит большинству"))
    }
}

/** Вход в MAX и звонок MAX (2.2.17): в «Аккаунт MAX» и в «Канал входа» при выборе MAX. */
@Composable
private fun MaxAccountControls() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val personalMax = remember { com.wdtt.client.max.PersonalMax(ctx) }
    var maxBound by remember { mutableStateOf(personalMax.bound()) }
    var maxBusy by remember { mutableStateOf(false) }
    var maxNote by remember { mutableStateOf<String?>(null) }
    com.wdtt.client.ui.components.control.ArdttButton(
        text = if (maxBound) "Отвязать MAX" else "Войти в MAX",
        variant = if (maxBound) com.wdtt.client.ui.components.control.ArdttButtonVariant.Outlined
            else com.wdtt.client.ui.components.control.ArdttButtonVariant.Primary,
        busy = maxBusy,
        enabled = !maxBusy,
        onClick = {
            if (maxBound) {
                personalMax.unbind(); maxBound = false; maxNote = null
                return@ArdttButton
            }
            scope.launch {
                maxBusy = true
                val r = com.wdtt.client.max.MaxLoginActivity.login((ctx as? android.app.Activity) ?: ctx)
                maxBound = personalMax.bound()
                if (r.isSuccess && maxBound) {
                    // 2.2.15: сразу войти в звонок MAX (создать и получить TURN), как вход в звонок VK.
                    maxNote = "MAX привязан. Вхожу в звонок…"
                    maxNote = runCatching { personalMax.credentials() }.fold(
                        onSuccess = {
                            // Канал MAX и туннель включён — сразу через новый звонок.
                            val maxChannel = com.wdtt.client.SettingsStore(ctx).vkAuthMode.first().equals(com.wdtt.client.SettingsStore.VK_AUTH_MAX, true)
                            val reconnect = maxChannel && com.wdtt.client.TunnelManager.running.value
                            if (reconnect) com.wdtt.client.TunnelControl.restart(ctx)
                            "Звонок MAX готов: OBS вошёл в звонок (серверов ${it.urls.size})." +
                                if (reconnect) " Переподключаюсь через MAX." else ""
                        },
                        onFailure = { "MAX привязан, но войти в звонок не удалось: ${it.message}" },
                    )
                } else {
                    maxNote = r.exceptionOrNull()?.message ?: "Вход в MAX не завершён"
                }
                maxBusy = false
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    (maxNote ?: if (maxBound) "MAX привязан: группа для звонка есть." else null)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}
