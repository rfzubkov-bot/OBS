package com.wdtt.client.ui.home

import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.outlined.Add

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.togetherWith
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.ui.graphics.lerp
import androidx.compose.material3.Icon
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.MainActivity
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelManager
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.AutoPower
import com.wdtt.client.lite.PowerLevel
import com.wdtt.client.lite.SubscriptionText
import com.wdtt.client.lite.SubscriptionTone
import com.wdtt.client.lite.TunnelActions
import com.wdtt.client.ui.components.layout.ArdttBottomChrome
import com.wdtt.client.ui.profiles.ProfileSheet
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

internal object ToneColors {
    val Warn = Color(0xFFF59E0B)
    val Critical = Color(0xFFEF4444)
}

/** Перевод разработчику через СБП: страница Т-Банка с выбором банка. */
private const val DONATE_URL =
    "https://t.tb.ru/c2c-qr-choose-bank?requisiteNumber=+79270029393&bankCode=100000000004"

@Composable
fun HomeScreen(settingsStore: SettingsStore, onOpenProfiles: () -> Unit, onAddProfile: () -> Unit = onOpenProfiles) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lite = remember { LiteSettings(context) }
    val profilesStore = remember { ProfilesStore(context) }

    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val connecting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val reconnecting by TunnelManager.isReconnecting.collectAsStateWithLifecycle()
    val since by TunnelManager.connectedSinceMs.collectAsStateWithLifecycle()
    val ping by TunnelManager.pingMs.collectAsStateWithLifecycle()
    val downMb by TunnelManager.trafficDownMb.collectAsStateWithLifecycle()
    val upMb by TunnelManager.trafficUpMb.collectAsStateWithLifecycle()
    // 2.2.21: трафик сеанса — прошлые запуски клиента внутри сеанса плюс текущий.
    val session by com.wdtt.client.lite.SessionTracker.state.collectAsStateWithLifecycle()
    var sessionCard by remember { mutableStateOf<SessionCard?>(null) }
    val downActive by TunnelManager.downActive.collectAsStateWithLifecycle()
    val upActive by TunnelManager.upActive.collectAsStateWithLifecycle()
    val linkProblem by TunnelManager.linkProblem.collectAsStateWithLifecycle()
    val trustedPause by TunnelManager.trustedPause.collectAsStateWithLifecycle()
    val state = when {
        connecting || reconnecting -> TunnelUiState.Connecting
        running && linkProblem != null -> TunnelUiState.Connecting
        running -> TunnelUiState.On
        else -> TunnelUiState.Off
    }

    // Null until the saved level is read: the card and the button appear with the right
    // colors at once instead of sliding over from the default level.
    val levelLoaded by lite.powerLevel.collectAsStateWithLifecycle(null)
    val level = levelLoaded ?: PowerLevel.Default
    val powerAuto by lite.powerAuto.collectAsStateWithLifecycle(false)
    // Slider thumb position, shared by the power card and the connect button.
    val powerPos = remember(levelLoaded != null) { androidx.compose.animation.core.Animatable(level.ordinal / 2f) }
    val warnDays by lite.warnDays.collectAsStateWithLifecycle(LiteSettings.DEFAULT_WARN_DAYS)
    val profileId by settingsStore.currentProfileId.collectAsStateWithLifecycle("")
    val profiles by profilesStore.profiles.collectAsStateWithLifecycle(emptyList())
    val profile = profiles.firstOrNull { it.id == profileId }
    val subFlow = remember(profileId) { if (profileId.isBlank()) flowOf(null) else lite.subscription(profileId) }
    val sub by subFlow.collectAsState(null)
    val subView = SubscriptionText.view(sub, warnDays)

    // Once: the network type for the weak-network pause (on by default).
    val phoneStateAsk = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(Unit) {
        val asked = lite.phoneStateAsked.first()
        if (!asked && lite.pauseOnWeak.first() && !com.wdtt.client.lite.WeakNetworkPermission.granted(context)) {
            lite.markPhoneStateAsked()
            phoneStateAsk.launch(android.Manifest.permission.READ_PHONE_STATE)
        }
    }
    var sheetOpen by remember { mutableStateOf(false) }
    var pickOpen by remember { mutableStateOf(false) }
    var logsOpen by remember { mutableStateOf(false) }
    var donateOpen by remember { mutableStateOf(false) }

    // A failed start ends quietly in the engine; show its reason once.
    val fatal by TunnelManager.lastFatalError.collectAsStateWithLifecycle()
    LaunchedEffect(fatal) {
        val reason = fatal ?: return@LaunchedEffect
        Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
        // The binding can be reset right in the profile sheet.
        if (reason.contains("другому устройству")) sheetOpen = true
    }

    // The home screen widget mirrors level, profile and state.
    LaunchedEffect(level, profile?.name, state, ping) { com.wdtt.client.TunnelWidgetProvider.refresh(context) }

    // Real connection stages from the client, for the ring and the line under the button.
    val pipeline by TunnelManager.connectionPipeline.collectAsStateWithLifecycle()
    val stageView = com.wdtt.client.lite.ConnectionStages.view(pipeline, active = state != TunnelUiState.Off)
        ?.takeIf { state == TunnelUiState.Connecting || it.failed }

    // Vibration on results: connected, or an attempt that ended without connecting.
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    var prevState by remember { mutableStateOf(state) }
    LaunchedEffect(state) {
        when {
            state == TunnelUiState.On && prevState != TunnelUiState.On -> haptics.perform(com.wdtt.client.ui.motion.Haptic.Confirm)
            state == TunnelUiState.Off && prevState == TunnelUiState.Connecting -> haptics.perform(com.wdtt.client.ui.motion.Haptic.Reject)
        }
        prevState = state
    }

    // Refresh the subscription once the tunnel is up: the server is surely reachable then.
    LaunchedEffect(state, profileId) {
        if (state == TunnelUiState.On && profileId.isNotBlank()) TunnelActions.refreshSubscription(context, profileId)
    }

    // One screen without scrolling: the big button in the middle, stats and power at the bottom.
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 16.dp)
            .padding(top = 20.dp, bottom = ArdttBottomChrome.navigationReserve() + 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().widthIn(max = 460.dp), verticalAlignment = Alignment.CenterVertically) {
            // 2.2.23: no «OBS» title; the profile chip leads the row.
            ProfileChip(
                name = profile?.name?.let { com.wdtt.client.lite.CountryFlag.withFlag(it) } ?: "Нет профиля",
                value = if (profile == null) null else subView.short,
                tone = if (profile == null) SubscriptionTone.Unknown else subView.tone,
                ping = if (state == TunnelUiState.On) ping else 0L,
                onClick = {
                    when {
                        profiles.isEmpty() -> onAddProfile()
                        profile == null || profiles.size > 1 -> pickOpen = true
                        else -> sheetOpen = true
                    }
                },
                onLongClick = { haptics.perform(com.wdtt.client.ui.motion.Haptic.LongPress); logsOpen = true },
            )
            Spacer(Modifier.weight(1f))
            com.wdtt.client.ui.components.control.ArdttButton(
                icon = androidx.compose.material.icons.Icons.Outlined.Add,
                contentDescription = "Добавить ключ",
                variant = com.wdtt.client.ui.components.control.ArdttButtonVariant.Icon,
                onClick = onAddProfile,
            )
        }

        // 2.2.20: кнопка с подписью занимают свободное место между плитками и шкалой
        // мощности; на невысоком экране кнопка уменьшается, шкала остаётся видна.
        androidx.compose.foundation.layout.BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            val btnSize = (maxHeight - 64.dp).coerceIn(150.dp, 272.dp)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                // The button is drawn 15% larger; the box reserves the larger size.
                // 2.2.20: на невысоком экране кнопка уменьшается, чтобы шкала мощности
                // внизу оставалась видна (с панелью трафика она уезжала за край).
                Box(Modifier.size(btnSize), contentAlignment = Alignment.Center) {
                    val fit = btnSize / 272.dp
                    Box(Modifier.graphicsLayer { scaleX = 1.15f * fit; scaleY = 1.15f * fit }) {
                        ConnectButton(
                            state = state,
                            blend = powerPos.value,
                            stages = stageView,
                            onClick = {
                                haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                                when {
                                    trustedPause != null -> TunnelActions.disconnect(context)
                                    state == TunnelUiState.Off -> {
                                        val activity = context as? MainActivity ?: return@ConnectButton
                                        TunnelActions.connect(activity) { problem ->
                                            when (problem) {
                                                TunnelActions.Problem.NoProfile -> {
                                                    Toast.makeText(context, "Профиль не выбран.", Toast.LENGTH_SHORT).show()
                                                    onOpenProfiles()
                                                }
                                                TunnelActions.Problem.NoCallLink -> {
                                                    Toast.makeText(context, "Для подключения нужна ссылка на звонок VK.", Toast.LENGTH_LONG).show()
                                                    sheetOpen = true
                                                }
                                            }
                                        }
                                    }
                                    else -> TunnelActions.disconnect(context)
                                }
                            },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                val route by TunnelManager.route.collectAsStateWithLifecycle()
                StatusLine(state, level, stageView, route = route, problem = when {
                    trustedPause != null -> "Пауза: доверенная сеть «$trustedPause»"
                    reconnecting -> "Переподключение…"
                    running -> linkProblem
                    else -> null
                })
            }
        }
        StatsRow(
            visible = state == TunnelUiState.On,
            sinceMs = since,
            traffic = Traffic(
                sessionMb(downMb, session.baseDownMb),
                sessionMb(upMb, session.baseUpMb),
                downActive, upActive,
            ),
            arrowColor = lerp(
                lerp(levelColors(PowerLevel.Stable).accent, levelColors(PowerLevel.Balanced).accent, (powerPos.value * 2f).coerceIn(0f, 1f)),
                levelColors(PowerLevel.Maximum).neon[1],
                ((powerPos.value - 0.5f) * 2f).coerceIn(0f, 1f),
            ),
            ping = ping,
            onTime = { sessionCard = SessionCard.Time },
            onPing = { sessionCard = SessionCard.Ping },
        )
        Spacer(Modifier.height(10.dp))
        PowerCard(
            level = level,
            locked = false,
            onLevelChange = { new ->
                scope.launch {
                    lite.savePowerAuto(false)
                    lite.savePowerLevel(new)
                    // Connected: the streams restart with the new power, the VPN stays up.
                    if (running) {
                        settingsStore.saveWorkersPerHash(new.workers)
                        TunnelManager.changeWorkers(new.workers, force = true)
                    }
                }
            },
            modifier = Modifier.widthIn(max = 460.dp),
            pos = powerPos,
            compact = true,
            onCoffee = { donateOpen = true },
            auto = powerAuto,
            onAutoChange = { on ->
                scope.launch {
                    lite.savePowerAuto(on)
                    AutoPower.apply(context, reconnect = false)
                    if (running) TunnelManager.changeWorkers(AutoPower.workers(lite), force = true)
                }
            },
        )
    }

    if (logsOpen) LogsSheet(onDismiss = { logsOpen = false })
    sessionCard?.let { SessionCardSheet(it, onDismiss = { sessionCard = null }) }

    if (donateOpen) {
        com.wdtt.client.ui.components.surface.ArdttDialog(
            title = "Кофе разработчику",
            onDismissRequest = { donateOpen = false },
            confirmAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Перевести", onClick = {
                donateOpen = false
                try {
                    context.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(DONATE_URL))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(context, "Не найден браузер, чтобы открыть ссылку", Toast.LENGTH_SHORT).show()
                }
            }),
            dismissAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Закрыть", onClick = { donateOpen = false }),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "Если OBS выручает — можно угостить разработчика кофе. Нажмите «Перевести» и выберите свой банк или отсканируйте QR в приложении банка (СБП).",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                androidx.compose.foundation.Image(
                    painter = androidx.compose.ui.res.painterResource(com.wdtt.client.R.drawable.sbp_donate_qr),
                    contentDescription = "QR-код СБП для перевода",
                    modifier = Modifier
                        .size(240.dp)
                        .background(Color.White, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                        .padding(8.dp),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "Спасибо, что пользуетесь OBS 💙",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }


    // The app crashed last time: show what happened so it can be sent to the developer.
    var crash by remember { mutableStateOf(com.wdtt.client.lite.CrashLog.read(context)) }
    crash?.let { text ->
        com.wdtt.client.ui.components.surface.ArdttDialog(
            title = "Приложение было закрыто из-за ошибки",
            onDismissRequest = { com.wdtt.client.lite.CrashLog.clear(context); crash = null },
            confirmAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Скопировать", onClick = {
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Ошибка OBS", text))
                Toast.makeText(context, "Текст ошибки скопирован.", Toast.LENGTH_SHORT).show()
                com.wdtt.client.lite.CrashLog.clear(context)
                crash = null
            }),
            dismissAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Закрыть", onClick = {
                com.wdtt.client.lite.CrashLog.clear(context); crash = null
            }),
        ) {
            Text(
                text.lineSequence().take(14).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            )
        }
    }

    if (pickOpen) {
        ProfilePickSheet(
            profiles = profiles,
            activeId = profileId,
            onPick = { p ->
                pickOpen = false
                if (p.id != profileId && !com.wdtt.client.lite.WarpGuard.refuse(context, p)) scope.launch {
                    profilesStore.applyProfile(context, p.id)
                    com.wdtt.client.TunnelControl.applyNow(context, "Профиль: ${p.name}")
                }
            },
            onDetails = { pickOpen = false; if (profile != null) sheetOpen = true else onOpenProfiles() },
            onDismiss = { pickOpen = false },
        )
    }

    if (sheetOpen && profile != null) {
        ProfileSheet(
            profile = profile,
            isActive = true,
            ping = if (state == TunnelUiState.On) ping else 0L,
            onDismiss = { sheetOpen = false },
            onOtherProfiles = { sheetOpen = false; onOpenProfiles() },
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ProfileChip(name: String, value: String?, tone: SubscriptionTone, ping: Long, onClick: () -> Unit, onLongClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val toneColor = when (tone) {
        SubscriptionTone.Warn -> ToneColors.Warn
        SubscriptionTone.Critical, SubscriptionTone.Expired -> ToneColors.Critical
        else -> null
    }
    val bg by animateColorAsState(
        toneColor?.copy(alpha = 0.3f)?.compositeOver(scheme.surface) ?: scheme.surface,
        tween(300), label = "chip",
    )
    val dot by animateColorAsState(PingColors.of(ping) ?: scheme.outline.copy(alpha = 0.5f), tween(300), label = "dot")
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .border(1.dp, scheme.outline, RoundedCornerShape(50))
            // Long press opens the connection log (it was on the removed «OBS» title).
            .combinedClickable(role = Role.Button, onClickLabel = "Выбрать профиль", onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).background(dot, CircleShape))
        Text(
            name, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 140.dp),
        )
        if (value != null) {
            Text("· $value", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
internal fun StatusLine(state: TunnelUiState, level: PowerLevel, stage: com.wdtt.client.lite.StageView?, route: String = "", problem: String?) {
    val colors = levelColors(level)
    val scheme = MaterialTheme.colorScheme
    val led = when (state) {
        TunnelUiState.Off -> scheme.outline.copy(alpha = 0.5f)
        else -> if (level == PowerLevel.Maximum) colors.neon[1] else colors.accent
    }
    val failed = stage?.failed == true
    val lists by com.wdtt.client.WhitelistProbe.status.collectAsStateWithLifecycle()
    val whitelist = lists == com.wdtt.client.WhitelistProbe.Status.WHITELIST
    val ledColor by animateColorAsState(if (failed) PingColors.Bad else led, tween(300), label = "led")
    val text = when {
        stage != null -> com.wdtt.client.lite.ConnectionStages.line(stage, whitelist)
        state == TunnelUiState.Off -> problem ?: "Не подключено"
        state == TunnelUiState.Connecting -> problem ?: "Подключение…"
        // 2.2.70: чем на самом деле идёт трафик — канал VK/MAX или напрямую (WARP, ключ).
        route.isNotBlank() -> "Подключено · ${if (route.getOrNull(1)?.isUpperCase() == true) route else route.replaceFirstChar { it.lowercase() }}"
        else -> "Подключено"
    }
    // Shown while connecting: which stage out of how many.
    val counter = stage?.takeIf { !it.failed && !it.retrying && it.index < it.total }?.let { "${it.index + 1} из ${it.total}" }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(8.dp).background(ledColor, CircleShape))
        androidx.compose.animation.AnimatedContent(
            targetState = text,
            transitionSpec = {
                (androidx.compose.animation.fadeIn(tween(260, 100)) togetherWith androidx.compose.animation.fadeOut(tween(160)))
                    .using(androidx.compose.animation.SizeTransform(clip = false))
            },
            label = "stage",
        ) { t ->
            Text(
                t,
                style = MaterialTheme.typography.bodySmall,
                color = if (failed) PingColors.Bad else scheme.onSurfaceVariant,
            )
        }
        if (counter != null) {
            Text(counter, style = MaterialTheme.typography.bodySmall, color = scheme.outline)
        }
        // 2.2.11: метка белых списков после статуса; по нажатию — карточка с подробностями.
        val wl by com.wdtt.client.WhitelistProbe.details.collectAsStateWithLifecycle()
        val whitelistMark = state != TunnelUiState.Off && stage == null &&
            wl?.status == com.wdtt.client.WhitelistProbe.Status.WHITELIST
        var showWl by remember { mutableStateOf(false) }
        if (whitelistMark) {
            Text(
                "· белые списки",
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
                color = WhitelistOrange,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { showWl = true }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
        val shownDetails = wl
        if (showWl && shownDetails != null) WhitelistsSheet(shownDetails) { showWl = false }
    }
}

/** Session traffic for the middle tile. */
/** Трафик сеанса: текущий запуск клиента плюс прошлые запуски в этом сеансе; null — данных нет. */
internal fun sessionMb(current: Double?, base: Double): Double? =
    if (current == null && base <= 0.0) null else (current ?: 0.0) + base

internal data class Traffic(val downMb: Double?, val upMb: Double?, val downActive: Boolean, val upActive: Boolean)

/** Uptime, traffic, ping. Space is reserved even when hidden, so the screen does not jump. */
@Composable
internal fun StatsRow(
    visible: Boolean, sinceMs: Long, traffic: Traffic, arrowColor: Color, ping: Long,
    onTime: () -> Unit = {}, onPing: () -> Unit = {},
) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(400), label = "stats")
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(visible) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (visible) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    val uptime = if (visible && sinceMs > 0) {
        val s = ((now - sinceMs) / 1000).coerceAtLeast(0)
        if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
    } else "00:00"
    Row(
        Modifier
            .widthIn(max = 460.dp)
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .graphicsLayer {
                this.alpha = alpha
                translationY = (1f - alpha) * 10.dp.toPx()
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 2.2.34: строка без плиток; нажатие открывает подробности.
        StatCell("Пинг", Modifier.weight(1f), onPing) {
            PingColors.of(ping)?.let { Box(Modifier.size(8.dp).background(it, CircleShape)) }
            StatValue(if (ping > 0) "$ping мс" else "—")
        }
        StatDivider()
        StatCell("Время", Modifier.weight(1f), onTime) { StatValue(uptime) }
        StatDivider()
        TrafficCell(traffic, arrowColor, Modifier.weight(1f))
    }
}

private fun formatMb(mb: Double): String = when {
    mb >= 1024 -> "%.1f ГБ".format(mb / 1024).replace('.', ',')
    mb >= 10 -> "${mb.toInt()} МБ"
    else -> "%.1f МБ".format(mb).replace('.', ',')
}

/**
 * Total session traffic with two arrows. An arrow lights up and keeps drifting in its
 * direction while data moves that way; idle, it fades back.
 */
@Composable
private fun TrafficCell(traffic: Traffic, accent: Color, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val total = traffic.downMb?.let { it + (traffic.upMb ?: 0.0) }
    val motion = rememberMotionScale()
    val t = rememberInfiniteTransition(label = "traffic")
    val drift by t.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween((900 / motion.coerceAtLeast(0.01f)).toInt(), easing = LinearEasing), RepeatMode.Restart),
        label = "drift",
    )
    // 2.2.18: нажатие — «Статистика» за месяц (Россия / зарубеж).
    StatCell("Трафик", modifier, { TrafficStatsUi.open.value = true }) {
        Row(horizontalArrangement = Arrangement.spacedBy((-3).dp)) {
            FlowArrow(down = true, active = traffic.downActive, accent = accent, drift = drift)
            FlowArrow(down = false, active = traffic.upActive, accent = accent, drift = drift)
        }
        StatValue(total?.let { formatMb(it) } ?: "—")
    }
}

@Composable
private fun FlowArrow(down: Boolean, active: Boolean, accent: Color, drift: Float) {
    val idle = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
    val on by animateFloatAsState(if (active) 1f else 0f, tween(500), label = "arrow")
    val color = lerp(idle, accent, on)
    // Moves a few px in its direction and fades at the end of each stroke, like a stream.
    val shift = (drift - 0.5f) * 5f * on * (if (down) 1f else -1f)
    val a = 1f - on * 0.55f * kotlin.math.abs(drift - 0.5f) * 2f
    Icon(
        if (down) Icons.Rounded.ArrowDownward else Icons.Rounded.ArrowUpward,
        contentDescription = if (down) "Загрузка" else "Отдача",
        tint = color,
        modifier = Modifier
            .size(15.dp)
            .graphicsLayer {
                translationY = shift.dp.toPx()
                alpha = a
            },
    )
}

@Composable
private fun StatCell(label: String, modifier: Modifier, onClick: () -> Unit, value: @Composable () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) { value() }
    }
}

@Composable
private fun StatValue(text: String) =
    Text(text, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)

@Composable
private fun StatDivider() =
    Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical = 10.dp).background(MaterialTheme.colorScheme.outline))
