package com.wdtt.client.ui.profiles

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.MainActivity
import com.wdtt.client.PeerAddress
import com.wdtt.client.ProfilesStore
import com.wdtt.client.ProfileSubscription
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelManager
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.ParsedImport
import com.wdtt.client.lite.ProfileImport
import com.wdtt.client.lite.SubscriptionText
import com.wdtt.client.lite.SubscriptionTone
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonSize
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.control.ArdttTextField
import com.wdtt.client.ui.components.layout.ArdttBottomChrome
import com.wdtt.client.ui.components.layout.ArdttPageHeader
import com.wdtt.client.ui.components.surface.ArdttBottomSheet
import com.wdtt.client.ui.components.surface.ArdttDialog
import com.wdtt.client.ui.components.surface.ArdttDialogAction
import com.wdtt.client.ui.home.PingColors
import com.wdtt.client.ui.home.ToneColors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The home screen «+» asks the profiles screen to open its add sheet. */
object ProfilesUi {
    val openAdd = androidx.compose.runtime.mutableStateOf(false)
}

private object LastShown {
    var profiles: List<ConnectionProfile> = emptyList()
    var activeId = ""
    var subscriptions: List<ProfileSubscription> = emptyList()
}

@Composable
fun ProfilesScreen(settingsStore: SettingsStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { ProfilesStore(context) }
    // 3.0.7: первый кадр — с прошлыми значениями, а не с пустым списком: иначе экран «прыгает».
    val profiles by store.profiles.collectAsStateWithLifecycle(LastShown.profiles)
    val activeId by settingsStore.currentProfileId.collectAsStateWithLifecycle(LastShown.activeId)
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val ping by TunnelManager.pingMs.collectAsStateWithLifecycle()
    val subscriptions by store.subscriptions.collectAsStateWithLifecycle(LastShown.subscriptions)
    androidx.compose.runtime.SideEffect {
        LastShown.profiles = profiles
        LastShown.activeId = activeId
        LastShown.subscriptions = subscriptions
    }

    var addOpen by remember { mutableStateOf(false) }
    val addRequested by ProfilesUi.openAdd
    LaunchedEffect(addRequested) {
        if (addRequested) { addOpen = true; ProfilesUi.openAdd.value = false }
    }
    var subscriptionInput by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<ParsedImport?>(null) }
    var detailsId by remember { mutableStateOf<String?>(null) }
    val details = profiles.firstOrNull { it.id == detailsId }
    var deleting by remember { mutableStateOf<ConnectionProfile?>(null) }

    fun offer(text: String?, emptyMessage: String) {
        val parsed = text?.let { ProfileImport.parse(it) }
        when {
            parsed != null -> pending = parsed
            text != null && ProfileImport.looksLikeSubscriptionUrl(text) -> subscriptionInput = text.trim()
            else -> Toast.makeText(context, emptyMessage, Toast.LENGTH_SHORT).show()
        }
    }

    // Links and files opened from other apps land here.
    val incoming by MainActivity.pendingFileUri
    LaunchedEffect(incoming) {
        val uri = incoming ?: return@LaunchedEffect
        MainActivity.pendingFileUri.value = null
        offer(ProfileImport.readUri(context, uri), "Файл не содержит профиля.")
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch { offer(ProfileImport.readUri(context, uri), "Файл не содержит профиля.") }
    }

    val qrPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) scope.launch {
            offer(com.wdtt.client.lite.QrImage.read(context, uri), "На изображении нет QR-кода с профилем.")
        }
    }
    var warpOpen by remember { mutableStateOf(false) }

    // Response time of every profile (the header button); sorting by it saves the order.
    val pings = remember { androidx.compose.runtime.mutableStateMapOf<String, Long>() }
    var pinging by remember { mutableStateOf(false) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    // Manual order: long-press a profile and drag it; the order is saved on release.
    val order = remember { androidx.compose.runtime.mutableStateListOf<String>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(0f) }
    LaunchedEffect(profiles) {
        if (draggingId == null) {
            order.clear()
            order.addAll(profiles.map { it.id })
        }
    }
    var kindFilter by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("all") }
    val byId = profiles.associateBy { it.id }
    val ordered = order.mapNotNull { byId[it] } + profiles.filter { it.id !in order }
    // Ключи подписки живут внутри её карточки, в общем списке — только отдельные.
    val subGroups = subscriptions.map { it.groupId }.filter { it.isNotBlank() }.toSet()
    val bySub = ordered.filter { it.groupId in subGroups }.groupBy { it.groupId }
    val single = ordered.filter { it.groupId !in subGroups }
    val refreshing = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    var settingsSub by remember { mutableStateOf<ProfileSubscription?>(null) }
    var renameSub by remember { mutableStateOf<ProfileSubscription?>(null) }
    var deletingSub by remember { mutableStateOf<ProfileSubscription?>(null) }
    fun measure(list: List<ConnectionProfile>) {
        if (pinging) return
        scope.launch {
            pinging = true
            // Подключённый WARP вторым соединением не проверяется: оно прервало бы рабочее.
            val busyWarp = list.firstOrNull { it.isWarp && running && it.id == activeId }
            busyWarp?.let { pings[it.id] = if (ping > 0) ping else PING_FAILED }
            val servers = list.filter { it.id != busyWarp?.id }
            servers.forEach { pings[it.id] = PING_MEASURING }
            com.wdtt.client.lite.ProfilePing.measureAll(context, servers) { id, ms -> pings[id] = ms ?: PING_FAILED }
            pinging = false
        }
    }
    com.wdtt.client.ui.components.layout.GlassHeaderPage(
        title = "Профили",
        scrolled = profiles.isNotEmpty() && listState.canScrollBackward,
        backdrop = com.wdtt.client.ui.components.surface.rememberScreenGlass(),
        actions = {
            if (profiles.size > 0) ArdttButton(
                icon = androidx.compose.material.icons.Icons.Outlined.NetworkCheck,
                contentDescription = "Проверить пинг профилей",
                variant = ArdttButtonVariant.Icon,
                busy = pinging,
                onClick = { pings.clear(); measure(profiles) },
            )
            ArdttButton(
                icon = Icons.Outlined.Add,
                contentDescription = "Добавить профиль",
                variant = ArdttButtonVariant.Icon,
                onClick = { addOpen = true },
            )
        },
    ) { top ->
        if (profiles.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(top = top)) { EmptyProfiles(onAdd = { addOpen = true }) }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = top + 4.dp, bottom = ArdttBottomChrome.navigationReserve() + 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 2.2.71: режимы подключения, журнал, сайты и статистика — здесь, а не на главной.
                item(key = "controls") { ProfileControls(settingsStore, byId[activeId]) }
                if (ordered.size > 1) {
                    item(key = "auto_switch") {
                        val lite = remember { LiteSettings(context) }
                        val auto by lite.autoSwitch.collectAsStateWithLifecycle(false)
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Авто", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                                Text(
                                    if (auto) "Если профиль не работает ${com.wdtt.client.lite.AutoSwitch.BAD_FOR_MS / 1000} с, подключается следующий по списку, и так по кругу."
                                    else "Переключаться на следующий профиль, если текущий не работает.",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            com.wdtt.client.ui.components.control.LiteSwitch(checked = auto, onCheckedChange = { on -> scope.launch { lite.saveAutoSwitch(on) } })
                        }
                    }
                }
                if (pings.isNotEmpty() && !pinging && ordered.size > 1) {
                    item(key = "sort_by_ping") {
                        ArdttButton(
                            text = "Отсортировать по пингу",
                            variant = ArdttButtonVariant.Outlined,
                            size = ArdttButtonSize.Compact,
                            onClick = {
                                val ids = ordered.sortedBy { p ->
                                    pings[p.id]?.takeIf { it > 0 } ?: Long.MAX_VALUE
                                }.map { it.id }
                                order.clear(); order.addAll(ids)
                                scope.launch { store.reorderProfiles(ids) }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                // 2.2.71: фильтр по типу ключа.
                if (subscriptions.isNotEmpty() || single.map { kindTab(it) }.distinct().size > 1) {
                    item(key = "kind_filter") {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("all" to "Все", "obs" to "ОБС", "warp" to "WARP", "key" to "VLESS и др.", "sub" to "Подписки").forEach { (k, t) ->
                                if (k == "all" || (k == "sub" && subscriptions.isNotEmpty()) || single.any { kindTab(it) == k }) {
                                    com.wdtt.client.ui.minimal.MChip(t, selected = kindFilter == k, onClick = { kindFilter = k })
                                }
                            }
                        }
                    }
                }
                if (kindFilter == "all" || kindFilter == "sub") {
                    items(subscriptions, key = { "sub:" + it.id }) { sub ->
                        val keys = bySub[sub.groupId].orEmpty()
                        SubscriptionCard(
                            sub = sub,
                            keys = keys,
                            activeId = activeId,
                            pings = pings,
                            busy = refreshing[sub.id] == true,
                            actions = SubscriptionActions(
                                refresh = {
                                    scope.launch {
                                        refreshing[sub.id] = true
                                        val result = store.refreshSubscription(sub.id)
                                        refreshing[sub.id] = false
                                        ensureActive(context, settingsStore, store)
                                        Toast.makeText(context, result.fold({ "Подписка обновлена." }, { "Не удалось обновить подписку." }), Toast.LENGTH_SHORT).show()
                                    }
                                },
                                settings = { settingsSub = sub },
                                ping = { measure(keys) },
                                rename = { renameSub = sub },
                                copyLink = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Подписка", sub.url))
                                    Toast.makeText(context, "Ссылка скопирована.", Toast.LENGTH_SHORT).show()
                                },
                                delete = { deletingSub = sub },
                            ),
                            onKey = { detailsId = it },
                        )
                    }
                }
                items(single.filter { kindFilter == "all" || kindTab(it) == kindFilter }, key = { it.id }) { p ->
                    val dragging = draggingId == p.id
                    Box(
                        Modifier
                            .zIndex(if (dragging) 1f else 0f)
                            .graphicsLayer {
                                translationY = if (dragging) dragOffset else 0f
                                val s = if (dragging) 1.03f else 1f
                                scaleX = s; scaleY = s
                            }
                            .pointerInput(p.id) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        draggingId = p.id
                                        dragOffset = 0f
                                        haptics.perform(com.wdtt.client.ui.motion.Haptic.Tick)
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragOffset += amount.y
                                        val items = listState.layoutInfo.visibleItemsInfo
                                        val me = items.firstOrNull { it.key == p.id } ?: return@detectDragGesturesAfterLongPress
                                        val center = me.offset + dragOffset + me.size / 2f
                                        val target = items.firstOrNull { it.key != p.id && center > it.offset && center < it.offset + it.size }
                                            ?: return@detectDragGesturesAfterLongPress
                                        val from = order.indexOf(p.id)
                                        val to = order.indexOf(target.key as String)
                                        if (from >= 0 && to >= 0) {
                                            order.add(to, order.removeAt(from))
                                            dragOffset -= (target.offset - me.offset)
                                            haptics.perform(com.wdtt.client.ui.motion.Haptic.Tick)
                                        }
                                    },
                                    onDragEnd = {
                                        draggingId = null
                                        dragOffset = 0f
                                        val ids = order.toList()
                                        scope.launch { store.reorderProfiles(ids) }
                                    },
                                    onDragCancel = { draggingId = null; dragOffset = 0f },
                                )
                            },
                    ) {
                        ProfileRow(
                            profile = p,
                            active = p.id == activeId,
                            ping = if (running && p.id == activeId) ping else 0L,
                            measured = pings[p.id],
                            onClick = { detailsId = p.id },
                        )
                    }
                }
                if (single.size > 1) {
                    item(key = "reorder_hint") {
                        Text(
                            "Чтобы изменить порядок, удерживайте профиль и перетащите его.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        )
                    }
                }
            }
        }
    }

    if (addOpen) {
        AddProfileSheet(
            showWarp = profiles.none { it.isWarp },
            onDismiss = { addOpen = false },
            onScan = { scanQr(context) { offer(it, "QR-код не содержит профиля.") } },
            onGallery = { qrPicker.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            onPaste = { offer(readClipboard(context), "В буфере обмена нет профиля.") },
            onFile = { filePicker.launch(arrayOf("*/*")) },
            onSubscription = { subscriptionInput = "" },
            onWarp = { warpOpen = true },
        )
    }

    if (warpOpen) {
        var busy by remember { mutableStateOf(false) }
        WarpDialog(busy, onDismiss = { warpOpen = false }) {
            busy = true
            scope.launch {
                com.wdtt.client.lite.WarpRegistration.register().onSuccess {
                    store.saveProfile(it)
                    ensureActive(context, settingsStore, store)
                    Toast.makeText(context, "Профиль WARP добавлен.", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(context, "Регистрация не выполнена: Cloudflare не отвечает.", Toast.LENGTH_LONG).show()
                }
                busy = false
                warpOpen = false
            }
        }
    }

    subscriptionInput?.let { initial ->
        var url by remember(initial) { mutableStateOf(initial) }
        var busy by remember { mutableStateOf(false) }
        ArdttDialog(
            title = "Подписка",
            onDismissRequest = { if (!busy) subscriptionInput = null },
            confirmAction = ArdttDialogAction("Добавить", enabled = url.isNotBlank() && !busy, onClick = {
                busy = true
                scope.launch {
                    val result = store.addSubscription(url.trim())
                    busy = false
                    result.onSuccess {
                        subscriptionInput = null
                        ensureActive(context, settingsStore, store)
                        Toast.makeText(context, "Подписка добавлена.", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(context, it.message ?: "Не удалось загрузить подписку.", Toast.LENGTH_LONG).show()
                    }
                }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { subscriptionInput = null }),
        ) {
            ArdttTextField(value = url, onValueChange = { url = it }, label = "Ссылка на подписку", placeholder = "https://…")
        }
    }

    settingsSub?.let { sub ->
        SubscriptionSettingsDialog(sub, onDismiss = { settingsSub = null }) { hours, pingSwitch ->
            settingsSub = null
            scope.launch {
                val now = store.getSubscriptionOnce(sub.id) ?: return@launch
                store.saveSubscription(now.copy(autoHours = hours, pingSwitch = pingSwitch))
            }
        }
    }

    renameSub?.let { sub ->
        SubscriptionRenameDialog(sub, onDismiss = { renameSub = null }) { name ->
            renameSub = null
            scope.launch { store.renameSubscription(sub.id, name) }
        }
    }

    deletingSub?.let { sub ->
        ArdttDialog(
            title = "Удалить подписку «${sub.name}»?",
            onDismissRequest = { deletingSub = null },
            confirmAction = ArdttDialogAction("Удалить", destructive = true, onClick = {
                deletingSub = null
                scope.launch {
                    store.deleteSubscription(sub.id)
                    ensureActive(context, settingsStore, store)
                }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { deletingSub = null }),
        ) {
            Text("Все её ключи удалятся вместе с ней.")
        }
    }

    pending?.let { parsed ->
        ImportPreviewSheet(
            parsed = parsed,
            onDismiss = { pending = null },
            onAdd = { checks ->
                scope.launch {
                    val single = parsed.profiles.singleOrNull()
                    if (single != null) {
                        store.saveProfile(single)
                    } else {
                        // Same ids as in the preview, so the server answers stay attached to them.
                        val groupId = store.resolveGroupIdForImport(parsed.suggestedName?.ifBlank { null } ?: "Импорт")
                        parsed.profiles.forEach { store.saveProfile(it.copy(groupId = groupId)) }
                    }
                    // Keep what the server reported, so the profile shows its subscription right away.
                    val lite = LiteSettings(context)
                    checks.forEach { (id, c) ->
                        if (c is com.wdtt.client.lite.ProfileStatusClient.Check.Ok) lite.saveSubscription(id, c.info)
                    }
                    pending = null
                    ensureActive(context, settingsStore, store)
                    Toast.makeText(context, if (single != null) "Профиль добавлен." else "Профили добавлены.", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    details?.let { p ->
        val isActive = p.id == activeId
        ProfileSheet(
            profile = p,
            isActive = isActive,
            ping = if (running && isActive) ping else 0L,
            onDismiss = { detailsId = null },
            onMakeActive = {
                if (!com.wdtt.client.lite.WarpGuard.refuse(context, p)) scope.launch {
                    store.applyProfile(context, p.id)
                    detailsId = null
                    // 2.2.17: VPN включён — сразу на выбранный профиль.
                    com.wdtt.client.TunnelControl.applyNow(context, "Профиль: ${p.name}")
                }
            },
            onDelete = { detailsId = null; deleting = p },
        )
    }

    deleting?.let { p ->
        val isActiveAndRunning = p.id == activeId && running
        ArdttDialog(
            title = "Удалить профиль?",
            onDismissRequest = { deleting = null },
            confirmAction = ArdttDialogAction("Удалить", destructive = true, enabled = !isActiveAndRunning, onClick = {
                scope.launch {
                    store.deleteProfile(p.id)
                    if (p.id == activeId) settingsStore.saveCurrentProfile("", "")
                    ensureActive(context, settingsStore, store)
                    deleting = null
                }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { deleting = null }),
        ) {
            Text(
                if (isActiveAndRunning) "Профиль используется. Удаление доступно после отключения."
                else "«${p.name.ifBlank { "Профиль" }}» будет удалён с устройства.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** With no active profile, the first one becomes active, so «Подключиться» works right away. */
private suspend fun ensureActive(context: Context, settings: SettingsStore, store: ProfilesStore) {
    val current = settings.currentProfileId.first()
    if (current.isNotBlank() && store.getProfileOnce(current) != null) return
    store.profiles.first().firstOrNull()?.let { store.applyProfile(context, it.id) }
}

private fun readClipboard(context: Context): String? = try {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
} catch (_: Exception) {
    null
}

private fun scanQr(context: Context, onText: (String?) -> Unit) {
    val activity = MainActivity.currentActivity ?: return
    try {
        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(activity)
            .startScan()
            .addOnSuccessListener { onText(it.rawValue) }
            .addOnFailureListener { /* cancelled or not available */ }
    } catch (_: Exception) {
        Toast.makeText(context, "Сканер QR-кодов недоступен на этом устройстве.", Toast.LENGTH_LONG).show()
    }
}

internal const val WARP_ABOUT = "Подключение через Cloudflare, без сервера и ключа ОБС.\nПри белых списках может не работать."

private const val PING_MEASURING = 0L
private const val PING_FAILED = -1L

@Composable
private fun ProfileRow(profile: ConnectionProfile, active: Boolean, ping: Long, measured: Long? = null, onClick: () -> Unit) {
    val context = LocalContext.current
    val lite = remember { LiteSettings(context) }
    val sub by remember(profile.id) { lite.subscription(profile.id) }.collectAsState(null)
    val warnDays by lite.warnDays.collectAsStateWithLifecycle(LiteSettings.DEFAULT_WARN_DAYS)
    val view = SubscriptionText.view(sub, warnDays)
    val scheme = MaterialTheme.colorScheme
    val toneColor = when (view.tone) {
        SubscriptionTone.Warn -> ToneColors.Warn
        SubscriptionTone.Critical, SubscriptionTone.Expired -> ToneColors.Critical
        else -> scheme.onSurfaceVariant
    }
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surface)
            .then(if (active) Modifier.border(1.5.dp, scheme.primary.copy(alpha = 0.6f), shape) else Modifier)
            .clickable(role = Role.Button, onClickLabel = "Открыть сведения о профиле", onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(12.dp)
                .background(if (active) (PingColors.of(ping) ?: scheme.primary) else scheme.outline.copy(alpha = 0.3f), CircleShape),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                com.wdtt.client.lite.CountryFlag.withFlag(profile.name.ifBlank { "Профиль" }),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (profile.isWarp) "Cloudflare" else if (profile.isProxy) "${com.wdtt.client.lite.ProxyLinks.info(profile.password)?.title ?: "Прокси"} · ${PeerAddress.host(profile.peer)}"
                else PeerAddress.host(profile.peer),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            if (active) Text("Активный", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = scheme.primary)
            val rejectedAt by remember(profile.id) { lite.keyRejectedAt(profile.id) }.collectAsState(0L)
            if (rejectedAt > 0L && !profile.isProxy) {
                Text("ключ не принят", style = MaterialTheme.typography.labelMedium, color = ToneColors.Critical)
            } else if (sub != null) Text(view.short, style = MaterialTheme.typography.labelMedium, color = toneColor)
            when {
                measured == null -> Unit
                measured == PING_MEASURING -> Text("…", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                measured < 0 -> Text("нет ответа", style = MaterialTheme.typography.labelMedium, color = ToneColors.Critical)
                else -> Text("$measured мс", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = PingColors.of(measured) ?: scheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun AddProfileSheet(
    showWarp: Boolean,
    onDismiss: () -> Unit,
    onScan: () -> Unit,
    onGallery: () -> Unit,
    onPaste: () -> Unit,
    onFile: () -> Unit,
    onSubscription: () -> Unit,
    onWarp: () -> Unit,
) {
    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp)) {
        Text("Добавить профиль", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        AddOption(Icons.Outlined.QrCodeScanner, "Сканировать QR-код") { onDismiss(); onScan() }
        AddOption(Icons.Outlined.Image, "Выбрать QR-код из галереи") { onDismiss(); onGallery() }
        AddOption(Icons.Outlined.ContentPaste, "Вставить из буфера обмена") { onDismiss(); onPaste() }
        AddOption(Icons.Outlined.FolderOpen, "Открыть файл") { onDismiss(); onFile() }
        AddOption(Icons.Outlined.Link, "Добавить подписку по ссылке") { onDismiss(); onSubscription() }
        if (showWarp) AddOption(Icons.Outlined.Cloud, "Зарегистрировать WARP") { onDismiss(); onWarp() }
    }
}

@Composable
internal fun WarpDialog(busy: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ArdttDialog(
        title = "Регистрация WARP",
        onDismissRequest = { if (!busy) onDismiss() },
        confirmAction = ArdttDialogAction(if (busy) "Регистрация…" else "Зарегистрировать", enabled = !busy, onClick = onConfirm),
        dismissAction = ArdttDialogAction("Отмена", enabled = !busy, onClick = onDismiss),
    ) {
        Text(
            "$WARP_ABOUT\nРегистрация означает согласие с условиями Cloudflare.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun AddOption(icon: ImageVector, text: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun EmptyProfiles(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Профилей нет", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        Spacer(Modifier.height(8.dp))
        Text(
            "Профиль добавляется по ссылке, QR-коду, файлу или подписке.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))
        ArdttButton(text = "Добавить профиль", onClick = onAdd, size = ArdttButtonSize.Regular)
    }
}

/** 2.2.71: вкладка фильтра профилей: OBS, WARP или ключ VLESS/Trojan/SS. */
private fun kindTab(p: com.wdtt.client.ConnectionProfile): String = when {
    p.isWarp -> "warp"
    p.isProxy -> "key"
    else -> "obs"
}
