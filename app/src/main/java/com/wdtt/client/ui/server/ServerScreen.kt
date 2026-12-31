package com.wdtt.client.ui.server

import com.wdtt.client.lite.ReportDigest
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wdtt.client.SettingsStore
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.lite.SubscriptionText
import com.wdtt.client.servers.AdminApi
import com.wdtt.client.servers.KeyStatus
import com.wdtt.client.servers.ObsDevice
import com.wdtt.client.servers.ObsKey
import com.wdtt.client.servers.ObsLinks
import com.wdtt.client.servers.OwnServer
import com.wdtt.client.servers.OwnServerStore
import com.wdtt.client.servers.ServerActions
import com.wdtt.client.servers.ServerInfo
import com.wdtt.client.servers.SshDeployer
import com.wdtt.client.servers.WarpStatus
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Refresh
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonSize
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.control.ArdttChoice
import com.wdtt.client.ui.components.control.ArdttChoiceChip
import com.wdtt.client.ui.components.control.ArdttChoiceChipRow
import com.wdtt.client.ui.components.control.ArdttDigitsField
import com.wdtt.client.ui.components.control.ArdttOverflowMenu
import com.wdtt.client.ui.components.control.ArdttOverflowMenuItem
import com.wdtt.client.ui.components.control.ArdttPasswordField
import com.wdtt.client.ui.components.control.ArdttTextField
import com.wdtt.client.ui.components.feedback.ArdttCopyRow
import com.wdtt.client.ui.components.feedback.ArdttInlineFactRow
import com.wdtt.client.ui.components.feedback.ArdttStatusChip
import com.wdtt.client.ui.components.layout.ArdttBottomChrome
import com.wdtt.client.ui.components.surface.ArdttBottomSheet
import com.wdtt.client.ui.components.surface.ArdttDialog
import com.wdtt.client.ui.components.surface.ArdttDialogAction
import com.wdtt.client.ui.components.surface.ArdttQrCode
import com.wdtt.client.ui.components.surface.ArdttTerminalCard
import com.wdtt.client.ui.components.surface.rememberQrCode
import com.wdtt.client.ui.motion.Haptic
import com.wdtt.client.ui.motion.LocalAppHaptics
import com.wdtt.client.ui.profiles.VkAccountText
import com.wdtt.client.ui.profiles.rememberVkSignedIn
import com.wdtt.client.vkauth.VkLoginActivity
import com.wdtt.client.vkauth.VkSession
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Ok = Color(0xFF22C55E)
private val Warn = Color(0xFFF59E0B)
private val Bad = Color(0xFFEF4444)
private val Idle = Color(0xFF94A3B8)

private fun KeyStatus.color(): Color = when (this) {
    KeyStatus.Online -> Ok
    KeyStatus.Active -> Color(0xFF3B82F6)
    KeyStatus.NotUsed -> Idle
    KeyStatus.Expiring -> Warn
    KeyStatus.Expired, KeyStatus.Disabled -> Bad
}

internal fun bytes(n: Long): String {
    if (n <= 0) return "0 Б"
    val u = listOf("Б", "КБ", "МБ", "ГБ", "ТБ")
    var v = n.toDouble(); var i = 0
    while (v >= 1024 && i < u.lastIndex) { v /= 1024; i++ }
    return if (i == 0) "$n Б" else String.format(Locale("ru"), "%.1f %s", v, u[i])
}

internal fun duration(sec: Long): String {
    if (sec <= 0) return "—"
    val d = sec / 86400; val h = (sec % 86400) / 3600; val m = (sec % 3600) / 60
    return when {
        d > 0 -> "$d д $h ч"
        h > 0 -> "$h ч $m мин"
        else -> "$m мин"
    }
}

private fun dateText(sec: Long): String =
    if (sec <= 0) "без срока" else SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date(sec * 1000))

private fun copy(context: Context, label: String, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun share(context: Context, text: String) {
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Поделиться ключом"))
}

/** Server tab: deploy to a VPS, server data, VK call and OBS keys for friends and relatives. */
@Composable
fun ServerScreen() {
    val context = LocalContext.current
    val store = remember { OwnServerStore(context) }
    val servers by store.servers.collectAsState(initial = null)
    var selectedId by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf("clients") }
    val progress by SshDeployer.progress.collectAsState()
    LaunchedEffect(Unit) { SshDeployer.attach(context) }
    val changedKey by com.wdtt.client.servers.HostKeys.changed.collectAsState()
    changedKey?.let { (host, fingerprint) ->
        ArdttDialog(
            title = "Ключ сервера изменился",
            onDismissRequest = { com.wdtt.client.servers.HostKeys.changed.value = null },
            confirmAction = ArdttDialogAction("Доверять новому ключу", onClick = {
                com.wdtt.client.servers.HostKeys.of(context).forget(host)
                com.wdtt.client.servers.HostKeys.changed.value = null
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { com.wdtt.client.servers.HostKeys.changed.value = null }),
        ) {
            Text("Так бывает после переустановки VPS или при перехвате соединения.\nНовый ключ: $fingerprint\nПосле подтверждения повторите действие.")
        }
    }

    val list = servers
    val selected = list?.firstOrNull { it.id == selectedId } ?: list?.firstOrNull()
    val showForm = list != null && (list.isEmpty() || adding)

    val listState = rememberLazyListState()
    // 3.0.1: данные сводки живут на уровне вкладки, а не в элементе списка: элемент,
    // ушедший за экран, не грузит их заново и не меняет высоту (рывки при прокрутке).
    val summaryId = selected?.id
    var summaryKeys by remember(summaryId) { mutableStateOf<List<ObsKey>>(emptyList()) }
    var summaryInfo by remember(summaryId) { mutableStateOf<ServerInfo?>(null) }
    LaunchedEffect(summaryId, showForm) {
        val s = selected ?: return@LaunchedEffect
        if (showForm) return@LaunchedEffect
        while (true) {
            AdminApi.serverInfo(s).onSuccess { summaryInfo = it }
            AdminApi.listKeys(s).onSuccess { summaryKeys = it }
            delay(10_000)
        }
    }
    com.wdtt.client.ui.components.layout.GlassHeaderPage(
        title = "Сервер",
        scrolled = listState.canScrollBackward,
        backdrop = com.wdtt.client.ui.components.surface.rememberScreenGlass(),
    ) { top ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = top + 4.dp, bottom = ArdttBottomChrome.navigationReserve() + 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (list != null && list.isNotEmpty()) {
                item {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        list.forEach { s ->
                            ArdttChoiceChip(label = s.title, selected = !adding && s.id == selected?.id, enabled = true, onClick = { adding = false; selectedId = s.id })
                        }
                        ArdttChoiceChip(label = "+ Новый", selected = adding, enabled = true, onClick = { adding = true })
                    }
                }
            }
            if (progress.running || progress.log.isNotEmpty()) {
                item(key = "progress") { Pad { ProgressSection(progress) } }
            }
            if (showForm) {
                item(key = "form") {
                    Pad {
                        DeployForm(
                            initial = null,
                            onDeployed = { s -> adding = false; selectedId = s.id },
                        )
                    }
                }
            } else if (selected != null) {
                item(key = "update-" + selected.id) { Pad { UpdateBanner(selected) } }
                // 2.2.71: сводка для админа — всегда сверху, на любой вкладке.
                if (summaryInfo != null || summaryKeys.isNotEmpty()) {
                    item(key = "summary-" + selected.id) { Pad { KeysSummary(summaryKeys, summaryInfo, selected.id) { AdminApi.reports(selected).getOrNull() } } }
                }
                item(key = "tabs") {
                    Pad {
                        ArdttChoiceChipRow(
                            choices = listOf(ArdttChoice("clients", "Клиенты"), ArdttChoice("setup", "Звонки и WARP"), ArdttChoice("server", "Данные")),
                            selected = if (selected.calls.isEmpty() && tab == "clients") "setup" else tab,
                            onSelect = { tab = it },
                        )
                    }
                }
                val shown = if (selected.calls.isEmpty() && tab == "clients") "setup" else tab
                when (shown) {
                    "clients" -> item(key = "clients-" + selected.id) { Pad { ClientsSection(selected) } }
                    "setup" -> {
                        item(key = "calls-" + selected.id) { Pad { CallsSection(selected) } }
                        item(key = "warp-" + selected.id) { Pad { WarpSection(selected) } }
                        item(key = "backup-" + selected.id) { Pad { BackupSection(selected) } }
                    }
                    else -> item(key = "srv-" + selected.id) { Pad { ServerSection(selected, onRemoved = { selectedId = null }) } }
                }
            }
        }
    }
}

@Composable
private fun Pad(content: @Composable () -> Unit) = Box(Modifier.padding(horizontal = 16.dp)) { content() }

@Composable
private fun Section(title: String, trailing: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title.uppercase(),
                style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.weight(1f),
            )
            trailing?.invoke()
        }
        content()
    }
}

@Composable
private fun Hint(text: String, color: Color = Color.Unspecified) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = if (color == Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else color)

@Composable
private fun ProgressSection(p: SshDeployer.Progress) {
    Section("Установка") {
        if (p.running) {
            LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(6.dp)))
            Hint(p.step)
        }
        ArdttTerminalCard(text = p.log.joinToString("\n"), maxHeight = 220.dp)
        LogButtons()
        if (!p.running) {
            ArdttButton(text = "Скрыть журнал", variant = ArdttButtonVariant.Text, onClick = { SshDeployer.clearLog() }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Save the install and app log to Downloads, or send it to another app. */
@Composable
private fun LogButtons() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<String?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ArdttButton(text = "Сохранить журнал", variant = ArdttButtonVariant.Outlined, onClick = {
            scope.launch {
                saved = com.wdtt.client.servers.DeployLogExport.saveToDownloads(context)
                    .fold({ "Журнал сохранён: $it" }, { "Ошибка: ${it.message}" })
            }
        }, modifier = Modifier.weight(1f))
        ArdttButton(text = "Отправить", variant = ArdttButtonVariant.Outlined, onClick = {
            com.wdtt.client.servers.DeployLogExport.launchShare(context)
        }, modifier = Modifier.weight(1f))
    }
    saved?.let { Hint(it) }
}

/** Domain for the client keys: set, change, point to this server. */
@Composable
private fun DomainEditor(server: OwnServer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    if (server.domain.isBlank()) {
        Hint("Ключи клиентов указывают на IP. При переезде на другой сервер клиентам придётся отправить новые ключи. С доменом этого не нужно.", Warn)
    }
    note?.let { Hint(it) }
    ArdttButton(text = if (server.domain.isBlank()) "Указать домен" else "Изменить домен", variant = ArdttButtonVariant.Text, onClick = { open = true }, modifier = Modifier.fillMaxWidth())
    if (open) {
        var d by remember { mutableStateOf(server.domain) }
        var t by remember { mutableStateOf(server.duckToken) }
        var busy by remember { mutableStateOf(false) }
        var err by remember { mutableStateOf<String?>(null) }
        ArdttDialog(
            title = "Домен для ключей",
            onDismissRequest = { open = false },
            confirmAction = ArdttDialogAction("Сохранить", enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    val updated = server.copy(domain = d.trim().lowercase(), duckToken = t.trim())
                    ServerActions.updateDomain(updated)
                        .onSuccess { msg ->
                            OwnServerStore(context).save(updated)
                            // The own profile follows the new address.
                            ServerActions.ensureOwnKey(context, updated)
                            note = (msg.ifBlank { "Ключи указывают на IP сервера." }) +
                                "\nУже выданные ключи с прежним адресом нужно отправить клиентам один раз заново."
                            open = false
                        }
                        .onFailure { err = it.message }
                    busy = false
                }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { open = false }),
        ) {
            ArdttTextField(value = d, onValueChange = { d = it.trim().lowercase() }, label = "Домен", placeholder = "имя.duckdns.org")
            if (d.endsWith(".duckdns.org")) ArdttPasswordField(value = t, onValueChange = { t = it.trim() }, label = "Токен DuckDNS")
            Text(
                "Домен DuckDNS приложение само направляет на сервер после установки, обновления и восстановления копии.\nДругой домен направьте на IP ${server.host} у регистратора. Пустое поле — ключи с IP.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            err?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Bad) }
        }
    }
}

/** Updates the server program over SSH with the saved data, in one tap. */
@Composable
private fun UpdateServerButton(server: OwnServer, modifier: Modifier = Modifier, primary: Boolean = false) {
    val context = LocalContext.current
    val haptics = LocalAppHaptics.current
    val running = SshDeployer.progress.collectAsState().value.running
    ArdttButton(
        text = "Обновить сервер",
        variant = if (primary) ArdttButtonVariant.Primary else ArdttButtonVariant.Tonal,
        busy = running,
        enabled = !running,
        onClick = {
            ServerActions.appScope.launch {
                ServerActions.update(context, server)
                    .onSuccess { haptics.perform(Haptic.Confirm) }
                    .onFailure { haptics.perform(Haptic.Reject) }
            }
        },
        modifier = modifier,
    )
}

/** Shown when the server program is older or newer than the app. */
@Composable
private fun UpdateBanner(server: OwnServer) {
    val context = LocalContext.current
    val appVersion = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty() }
    var serverVersion by remember(server.id) { mutableStateOf<String?>(null) }
    val running = SshDeployer.progress.collectAsState().value.running
    val lastError by ServerActions.deployError.collectAsState()
    LaunchedEffect(server.id, running) {
        if (!running) AdminApi.serverInfo(server).onSuccess { serverVersion = it.version }.onFailure {
            // An old server without /admin/server answers 404: it needs the update too.
            if (it.message?.contains("Версия сервера") == true || it.message?.contains("Переустановите") == true) serverVersion = "старая"
        }
    }
    val sv = serverVersion ?: return
    if (appVersion.isBlank() || sv == appVersion) return
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Warn.copy(alpha = 0.14f)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Доступно обновление сервера", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
        Hint("Версия сервера: $sv, приложения: $appVersion.\nНовые функции работают после обновления. Клиенты, звонки и WARP сохранятся.")
        lastError?.takeIf { !running }?.let { Hint(it, Bad) }
        UpdateServerButton(server, modifier = Modifier.fillMaxWidth(), primary = true)
    }
}

// ==================== Deploy form ====================

@Composable
private fun DeployForm(initial: OwnServer?, onDeployed: (OwnServer) -> Unit, onCancel: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalAppHaptics.current
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var host by remember { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember { mutableStateOf((initial?.sshPort ?: 22).toString()) }
    var login by remember { mutableStateOf(initial?.sshLogin ?: "root") }
    var useKey by remember { mutableStateOf(initial?.usesKey == true) }
    var password by remember { mutableStateOf(initial?.sshPassword.orEmpty()) }
    var privateKey by remember { mutableStateOf(initial?.sshPrivateKey.orEmpty()) }
    var passphrase by remember { mutableStateOf(initial?.sshKeyPassphrase.orEmpty()) }
    var domain by remember { mutableStateOf(initial?.domain.orEmpty()) }
    var duckToken by remember { mutableStateOf(initial?.duckToken.orEmpty()) }
    var dns by remember { mutableStateOf(initial?.dns ?: SettingsStore.DEFAULT_SERVER_DNS) }
    // A new server is installed separately by default: another WDTT on the VPS stays untouched.
    var separate by remember { mutableStateOf(initial?.separate ?: true) }
    var basePort by remember { mutableStateOf((initial?.dtlsPort ?: 57000).toString()) }
    val base = basePort.toIntOrNull()
    val portOk = base != null && base in 1024..65532
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val running = SshDeployer.progress.collectAsState().value.running

    Section(if (initial == null) "Новый сервер" else "Переустановка") {
        Hint("Сервер WDTT устанавливается на VPS по SSH.\nНужен сервер Linux x86_64 с доступом root.")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Отдельная установка", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                Text(
                    if (separate) "Свой сервис, папка, сеть и порты. Другой WDTT на этом сервере не затрагивается."
                    else "Имена оригинального WDTT. Установленный на сервере WDTT будет заменён.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (separate) MaterialTheme.colorScheme.onSurfaceVariant else Warn,
                )
            }
            com.wdtt.client.ui.components.control.LiteSwitch(
                checked = separate,
                // An installed server keeps its kind: switching would leave its clients behind.
                enabled = initial == null,
                onCheckedChange = { on ->
                    separate = on
                    if (basePort == "57000" || basePort == "56000") basePort = if (on) "57000" else "56000"
                },
            )
        }
        ArdttDigitsField(
            value = basePort, onValueChange = { basePort = it }, label = "Начальный порт", maxLength = 5,
            enabled = initial == null,
            isError = !portOk,
            supportingText = if (portOk) "Порты ${base}–${base!! + 3}: WDTT, внутренний, панель, RAW. Откройте их в панели хостинга, если там есть фаервол."
                else "Порт от 1024 до 65532",
        )
        ArdttTextField(value = name, onValueChange = { name = it }, label = "Название", placeholder = "Например, Нидерланды")
        ArdttTextField(value = host, onValueChange = { host = it.trim() }, label = "IP-адрес сервера", placeholder = "1.2.3.4")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ArdttTextField(value = login, onValueChange = { login = it.trim() }, label = "Логин", modifier = Modifier.weight(1f))
            ArdttDigitsField(value = port, onValueChange = { port = it }, label = "Порт SSH", maxLength = 5, modifier = Modifier.weight(1f))
        }
        ArdttChoiceChipRow(
            choices = listOf(ArdttChoice("pass", "Пароль"), ArdttChoice("key", "SSH-ключ")),
            selected = if (useKey) "key" else "pass",
            onSelect = { useKey = it == "key" },
        )
        if (useKey) {
            ArdttTextField(value = privateKey, onValueChange = { privateKey = it }, label = "Закрытый ключ", placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----", singleLine = false, minLines = 3, maxLines = 6)
            ArdttPasswordField(value = passphrase, onValueChange = { passphrase = it }, label = "Пароль ключа (если есть)")
            ArdttPasswordField(value = password, onValueChange = { password = it }, label = "Пароль sudo (если вход не под root)")
        } else {
            ArdttPasswordField(value = password, onValueChange = { password = it }, label = "Пароль SSH")
        }

        ArdttTextField(value = domain, onValueChange = { domain = it.trim().lowercase() }, label = "Домен для ключей (необязательно)", placeholder = "имя.duckdns.org")
        if (domain.endsWith(".duckdns.org")) {
            ArdttPasswordField(value = duckToken, onValueChange = { duckToken = it.trim() }, label = "Токен DuckDNS")
        }
        Hint("С доменом ключи клиентов не меняются при переезде на другой сервер.\nБесплатный домен и токен выдаёт сайт duckdns.org.")
        Hint("Звонок VK создаётся после установки, при входе в аккаунт VK.")
        ServerDnsChoice(dns) { dns = it }
        var checking by remember { mutableStateOf(false) }
        var report by remember { mutableStateOf<SshDeployer.Result?>(null) }
        ArdttButton(
            text = "Проверить сервер",
            variant = ArdttButtonVariant.Outlined,
            busy = checking,
            enabled = !checking && !busy && !running && host.isNotBlank() && portOk &&
                (if (useKey) privateKey.isNotBlank() else password.isNotBlank()),
            onClick = {
                checking = true
                report = null
                val probe = (initial ?: OwnServer()).copy(
                    host = host.trim(), sshPort = port.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
                    sshLogin = login.ifBlank { "root" }, sshPassword = password,
                    sshPrivateKey = if (useKey) privateKey else "", sshKeyPassphrase = if (useKey) passphrase else "",
                    instance = if (separate) "obs" else "",
                    dtlsPort = base ?: 57000, wgPort = (base ?: 57000) + 1,
                    adminPort = (base ?: 57000) + 2, rawPort = (base ?: 57000) + 3,
                )
                ServerActions.appScope.launch {
                    report = SshDeployer.check(context, probe)
                    checking = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        report?.let { Hint(it.message, if (it.ok) Color.Unspecified else Bad) }
        val lastError by ServerActions.deployError.collectAsState()
        (error ?: lastError?.takeIf { !running })?.let { Hint(it, Bad); LogButtons() }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onCancel != null) {
                ArdttButton(text = "Отмена", variant = ArdttButtonVariant.Outlined, onClick = onCancel, modifier = Modifier.weight(1f))
            }
            ArdttButton(
                text = if (initial == null) "Установить" else "Переустановить",
                busy = busy || running,
                enabled = !busy && !running && host.isNotBlank() && portOk &&
                    (if (useKey) privateKey.isNotBlank() else password.isNotBlank()),
                onClick = {
                    error = null
                    ServerActions.deployError.value = null
                    busy = true
                    ServerActions.appScope.launch {
                        val base = (initial ?: OwnServer()).copy(
                            name = name.trim(), host = host.trim(), sshPort = port.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
                            sshLogin = login.ifBlank { "root" }, sshPassword = password,
                            dns = SettingsStore.parseIpv4List(dns).joinToString(",").ifBlank { SettingsStore.DEFAULT_SERVER_DNS },
                            sshPrivateKey = if (useKey) privateKey else "", sshKeyPassphrase = if (useKey) passphrase else "",
                            domain = domain.trim(), duckToken = duckToken.trim(),
                            instance = if (separate) "obs" else "",
                            dtlsPort = base ?: 57000, wgPort = (base ?: 57000) + 1,
                            adminPort = (base ?: 57000) + 2, rawPort = (base ?: 57000) + 3,
                            // A reinstall keeps the VK call; a new one is created on the server tab.
                            vkHash = initial?.vkHash.orEmpty(),
                        )
                        ServerActions.deploy(context, base)
                            .onSuccess { haptics.perform(Haptic.Confirm); onDeployed(it) }
                            .onFailure { haptics.perform(Haptic.Reject); error = it.message; ServerActions.deployError.value = it.message }
                        busy = false
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

// ==================== Server data ====================

@Composable
private fun ServerSection(server: OwnServer, onRemoved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember(server.id) { mutableStateOf<ServerInfo?>(null) }
    var error by remember(server.id) { mutableStateOf<String?>(null) }
    var loading by remember(server.id) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var reinstall by remember { mutableStateOf(false) }
    var confirmUninstall by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var restartDialog by remember { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }
    var editOpen by remember { mutableStateOf(false) }
    var moveStep by remember { mutableStateOf<String?>(null) }

    fun load() {
        if (loading) return
        loading = true
        scope.launch {
            AdminApi.serverInfo(server).onSuccess { info = it; error = null }.onFailure { error = it.message }
            loading = false
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(server.id, server.adminToken) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) { load(); delay(15_000) }
        }
    }

    if (reinstall) {
        DeployForm(initial = server, onDeployed = { reinstall = false; load() }, onCancel = { reinstall = false })
        return
    }

    if (editOpen) {
        var host by remember { mutableStateOf(server.host) }
        var login by remember { mutableStateOf(server.sshLogin) }
        var port by remember { mutableStateOf(server.sshPort.toString()) }
        var password by remember { mutableStateOf("") }
        var editError by remember { mutableStateOf<String?>(null) }
        val moving = moveStep != null
        val newIp = host.trim().isNotEmpty() && host.trim() != server.host.trim()
        ArdttDialog(
            title = "Изменить сервер",
            onDismissRequest = { if (!moving) editOpen = false },
            confirmAction = ArdttDialogAction(
                if (newIp) "Перенести" else "Сохранить",
                enabled = !moving && host.isNotBlank() && (!newIp || password.isNotBlank() || server.sshPassword.isNotBlank() || server.usesKey),
                onClick = {
                    editError = null
                    moveStep = if (newIp) "Начинаю перенос…" else "Сохраняю…"
                    ServerActions.appScope.launch {
                        ServerActions.editInPlace(
                            context, server, host, login, port.toIntOrNull()?.coerceIn(1, 65535) ?: 22, password,
                            onStep = { step -> moveStep = step },
                        ).onSuccess {
                            moveStep = null
                            editOpen = false
                            note = if (newIp) "Сервер перенесён на ${it.host}. Клиенты и их ключи сохранены." else "Данные сервера сохранены."
                            load()
                        }.onFailure {
                            moveStep = null
                            editError = it.message
                        }
                    }
                },
            ),
            dismissAction = ArdttDialogAction("Отмена", enabled = !moving, onClick = { editOpen = false }),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ArdttTextField(value = host, onValueChange = { host = it.trim() }, label = "IP-адрес сервера", placeholder = "1.2.3.4")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ArdttTextField(value = login, onValueChange = { login = it.trim() }, label = "Логин", modifier = Modifier.weight(1f))
                    ArdttDigitsField(value = port, onValueChange = { port = it }, label = "Порт SSH", maxLength = 5, modifier = Modifier.weight(1f))
                }
                ArdttPasswordField(
                    value = password, onValueChange = { password = it },
                    label = if (server.usesKey) "Пароль sudo (если нужен)" else "Новый пароль SSH (пусто — прежний)",
                )
                Hint(
                    if (newIp) "Сервер будет установлен на новый IP, клиенты и ключи перенесутся из резервной копии, домен ${server.publicHost.takeIf { server.domain.isNotBlank() } ?: ""} переключится сам. " +
                        (if (server.domain.isBlank()) "Без домена в ключах клиентам придётся отправить ключи заново." else "Клиентам ничего менять не нужно.")
                    else "Меняются только данные для входа по SSH, сервер не переустанавливается."
                )
                moveStep?.let { Hint(it) }
                editError?.let { Hint(it, Bad) }
            }
        }
    }

    Section("Данные сервера", trailing = {
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.MoreVert, contentDescription = "Действия") }
            ArdttOverflowMenu(expanded = menu, onDismissRequest = { menu = false }) {
                ArdttOverflowMenuItem(text = "Перезапустить сервис", onClick = {
                    menu = false
                    scope.launch { note = SshDeployer.restart(server).message; load() }
                })
                ArdttOverflowMenuItem(text = "Изменить IP и доступ", onClick = { menu = false; editOpen = true })
                ArdttOverflowMenuItem(text = "Переустановить", onClick = { menu = false; reinstall = true })
                ArdttOverflowMenuItem(text = "Сохранить журнал", onClick = {
                    menu = false
                    scope.launch { note = com.wdtt.client.servers.DeployLogExport.saveToDownloads(context).fold({ "Журнал сохранён: $it" }, { "Ошибка: ${it.message}" }) }
                })
                ArdttOverflowMenuItem(text = "Отправить журнал", onClick = {
                    menu = false
                    com.wdtt.client.servers.DeployLogExport.launchShare(context)
                })
                ArdttOverflowMenuItem(text = "Удалить с сервера", destructive = true, onClick = { menu = false; confirmUninstall = true })
                ArdttOverflowMenuItem(text = "Убрать из приложения", destructive = true, onClick = { menu = false; confirmForget = true })
            }
        }
    }) {
        val i = info
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(server.title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            when {
                i != null && error == null -> ArdttStatusChip("работает", Ok)
                error != null -> ArdttStatusChip("недоступен", Bad)
                else -> ArdttStatusChip("проверка…", Idle)
            }
        }
        ArdttInlineFactRow("IP-адрес", server.host)
        ArdttInlineFactRow("Адрес в ключах", server.publicHost)
        DomainEditor(server)
        ArdttInlineFactRow("SSH", "${server.sshLogin}@${server.host}:${server.sshPort}")
        ArdttInlineFactRow("Порт WDTT", server.dtlsPort.toString())
        ArdttInlineFactRow("Порт RAW", server.rawPort.toString())
        ArdttInlineFactRow("Порт панели", server.adminPort.toString())
        if (server.deployedAt > 0) ArdttInlineFactRow("Установлен", SimpleDateFormat("d MMM yyyy, HH:mm", Locale("ru")).format(Date(server.deployedAt)))
        if (i != null) {
            ArdttInlineFactRow("Система", listOf(i.os, i.kernel).filter { it.isNotBlank() }.joinToString(" · "))
            ArdttInlineFactRow("Имя хоста", i.hostname)
            ArdttInlineFactRow("Процессор", "${i.cpuCores} ядер · ${"%.0f".format(i.cpuPercent)}%" + (if (i.cpuModel.isNotBlank()) "\n${i.cpuModel}" else ""))
            ArdttInlineFactRow("Нагрузка", i.load)
            val memUsed = (i.memTotal - i.memAvailable).coerceAtLeast(0)
            ArdttInlineFactRow("Память", "${bytes(memUsed)} из ${bytes(i.memTotal)}")
            ArdttInlineFactRow("Диск", "свободно ${bytes(i.diskFree)} из ${bytes(i.diskTotal)}")
            ArdttInlineFactRow("Работает", "система ${duration(i.systemUptime)} · сервис ${duration(i.serviceUptime)}")
            ArdttInlineFactRow("Подключения", "${i.activeConns} активных · устройств в сети ${i.onlineDevices}")
            if (i.trafficSince > 0) {
                val month = SimpleDateFormat("LLLL", Locale("ru")).format(Date())
                ArdttInlineFactRow("Трафик за $month", "${bytes(i.monthDown + i.monthUp)} · ↓ ${bytes(i.monthDown)} · ↑ ${bytes(i.monthUp)}")
                ArdttInlineFactRow("Трафик за всё время", "${bytes(i.totalDown + i.totalUp)} · ↓ ${bytes(i.totalDown)} · ↑ ${bytes(i.totalUp)}")
                ArdttInlineFactRow("Трафик с запуска", "↓ ${bytes(i.bytesDown)} · ↑ ${bytes(i.bytesUp)}")
            } else {
                ArdttInlineFactRow("Трафик с запуска", "↓ ${bytes(i.bytesDown)} · ↑ ${bytes(i.bytesUp)}")
                Hint("Трафик за месяц и за всё время появится после обновления сервера.")
            }
            ArdttInlineFactRow("Ключи", "${i.keysActive} активных из ${i.keysTotal}")
            if (i.nat.isNotBlank()) ArdttInlineFactRow("NAT", i.nat)
            val appVersion = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty() }
            ArdttInlineFactRow("Версия сервера", i.version.ifBlank { "—" })
            if (appVersion.isNotBlank() && i.version != appVersion) {
                Hint("Версия сервера отличается от версии приложения ($appVersion).\nДля новых функций переустановите сервер: меню ⋮ → «Переустановить». Клиенты сохранятся.", Warn)
            }
        }
        error?.let { Hint(it, Bad) }
        note?.let { Hint(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ArdttButton(text = "Обновить данные", variant = ArdttButtonVariant.Outlined, busy = loading, enabled = !loading, onClick = { load() }, modifier = Modifier.weight(1f))
            UpdateServerButton(server, modifier = Modifier.weight(1f))
        }
        ArdttButton(
            text = if (restarting) "Перезапуск…" else "Перезапустить сервер",
            variant = ArdttButtonVariant.Tonal,
            busy = restarting,
            enabled = !restarting,
            onClick = { restartDialog = true },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (restartDialog) {
        ArdttDialog(
            title = "Перезапустить сервер?",
            onDismissRequest = { restartDialog = false },
            confirmAction = ArdttDialogAction("Перезапустить", onClick = {
                restartDialog = false
                restarting = true
                scope.launch {
                    // Through the panel first (seconds, no SSH); SSH when the panel does not answer.
                    note = if (AdminApi.restart(server).isSuccess) {
                        "Сервис перезапускается.\nКлиенты переподключатся сами через 5–10 секунд."
                    } else SshDeployer.restart(server).message
                    delay(8_000)
                    restarting = false
                    load()
                }
            }),
            dismissAction = ArdttDialogAction("Перезагрузить VPS", onClick = {
                restartDialog = false
                restarting = true
                scope.launch {
                    note = SshDeployer.reboot(server).message
                    delay(60_000)
                    restarting = false
                    load()
                }
            }),
        ) {
            Text(
                "«Перезапустить» — перезапуск сервиса WDTT, занимает несколько секунд.\n«Перезагрузить VPS» — перезагрузка всей машины, около минуты.\nКлиенты на это время отключатся и затем подключатся сами.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }

    if (confirmUninstall) {
        ArdttDialog(
            title = "Удалить сервер WDTT?",
            onDismissRequest = { confirmUninstall = false },
            confirmAction = ArdttDialogAction("Удалить", destructive = true, onClick = {
                confirmUninstall = false
                scope.launch { note = SshDeployer.uninstall(server).message; load() }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { confirmUninstall = false }),
        ) { Text("Сервис будет остановлен и удалён с VPS.\nКлючи перестанут работать.", style = MaterialTheme.typography.bodyMedium) }
    }
    if (confirmForget) {
        ArdttDialog(
            title = "Убрать сервер из приложения?",
            onDismissRequest = { confirmForget = false },
            confirmAction = ArdttDialogAction("Убрать", destructive = true, onClick = {
                confirmForget = false
                scope.launch { OwnServerStore(context).delete(server.id); onRemoved() }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { confirmForget = false }),
        ) { Text("Сервер продолжит работать.\nДанные для входа и управления будут удалены с этого устройства.", style = MaterialTheme.typography.bodyMedium) }
    }
}

// ==================== VK calls ====================

@Composable
private fun CallsSection(server: OwnServer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalAppHaptics.current
    var vkSignedIn by rememberVkSignedIn()
    var busy by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var noteBad by remember { mutableStateOf(false) }
    val calls = server.calls
    // Results of «Проверить звонки», by hash.
    val checks = remember(server.id) { androidx.compose.runtime.mutableStateMapOf<String, com.wdtt.client.HashCheckResult>() }
    var checking by remember { mutableStateOf(false) }

    fun act(tag: String, ok: String, block: suspend () -> kotlin.Result<*>) {
        busy = tag
        ServerActions.appScope.launch {
            block()
                .onSuccess { note = ok; noteBad = false; haptics.perform(Haptic.Confirm) }
                .onFailure { note = it.message; noteBad = true; haptics.perform(Haptic.Reject) }
            busy = null
        }
    }

    fun signInThen(then: () -> Unit) {
        busy = "login"
        ServerActions.appScope.launch {
            val r = VkLoginActivity.login((context as? android.app.Activity) ?: context)
            vkSignedIn = VkSession.hasSessionCookie()
            busy = null
            if (r.isFailure || !vkSignedIn) {
                VkSession.clear(); vkSignedIn = false
                note = VkAccountText.LOGIN_CANCELLED; noteBad = true
                haptics.perform(Haptic.Reject)
            } else then()
        }
    }

    Section("Звонки VK") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Звонков: ${calls.size} из ${OwnServer.MAX_CALLS}", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
            if (vkSignedIn) ArdttStatusChip("VK подключён", Ok) else ArdttStatusChip("нет входа в VK", if (calls.isEmpty()) Warn else Idle)
        }
        Hint(
            if (calls.isEmpty()) "Сервер установлен, звонок VK ещё не создан.\nПосле входа в аккаунт VK приложение создаст звонок и запишет его в сервер и во все ключи."
            else "Первый звонок основной, остальные страховочные.\nЕсли звонок перестанет работать, клиент подключится через другой. Изменения приходят клиентам при следующей проверке подписки."
        )
        calls.forEachIndexed { i, h ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surface).padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(if (i == 0) "Основной" else "Страховочный $i", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(h, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    checks[h]?.let { r ->
                        val c = when (r.status) {
                            "ok" -> Ok
                            "checking", "solving_captcha" -> Idle
                            "dead" -> Bad
                            else -> Warn
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            androidx.compose.foundation.layout.Box(Modifier.size(8.dp).background(c, androidx.compose.foundation.shape.CircleShape))
                            Text(
                                if (r.status == "ok") "Звонок работает" else r.message,
                                style = MaterialTheme.typography.bodySmall, color = c,
                            )
                        }
                    }
                }
                IconButton(onClick = { copy(context, "VK", "https://vk.com/call/join/$h"); note = "Ссылка скопирована."; noteBad = false }) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "Скопировать")
                }
                IconButton(enabled = busy == null, onClick = {
                    val run = { act("re$h", "Звонок заменён новым.") { ServerActions.replaceCall(context, server, h) } }
                    if (vkSignedIn) run() else signInThen(run)
                }) { Icon(Icons.Outlined.Refresh, contentDescription = "Заменить новым") }
                if (calls.size > 1) {
                    IconButton(enabled = busy == null, onClick = { act("rm$h", "Звонок удалён.") { ServerActions.removeCall(context, server, h) } }) {
                        Icon(Icons.Outlined.Close, contentDescription = "Удалить")
                    }
                }
            }
        }
        if (calls.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ArdttButton(
                    text = if (checking) "Проверка…" else "Проверить звонки",
                    variant = ArdttButtonVariant.Tonal,
                    enabled = !checking,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        checking = true
                        checks.clear()
                        val list = calls.toList()
                        ServerActions.appScope.launch {
                            val main = kotlinx.coroutines.Dispatchers.Main
                            val res = com.wdtt.client.HashCheckHelper.checkHashes(
                                context.applicationContext,
                                list.mapIndexed { i, h -> (i + 1) to h },
                                onUpdate = { slot, r -> ServerActions.appScope.launch(main) { list.getOrNull(slot - 1)?.let { checks[it] = r } } },
                            )
                            kotlinx.coroutines.withContext(main) {
                                res.forEach { (slot, r) -> list.getOrNull(slot - 1)?.let { checks[it] = r } }
                                val alive = res.values.count { it.status == "ok" }
                                note = "Работают $alive из ${list.size}." + if (alive < list.size) "\nНерабочий звонок замените новым кнопкой ⟳." else ""
                                noteBad = alive < list.size
                                haptics.perform(if (alive == list.size) Haptic.Confirm else Haptic.Reject)
                                checking = false
                            }
                        }
                    },
                )
                ArdttButton(
                    text = "Скопировать все",
                    variant = ArdttButtonVariant.Tonal,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        copy(context, "VK", calls.joinToString(","))
                        note = "Хеши скопированы через запятую: ${calls.size}."; noteBad = false
                    },
                )
            }
        }
        note?.let { Hint(it, if (noteBad) Bad else Color.Unspecified) }
        if (noteBad && !checking && checks.isEmpty()) LogButtons()
        if (calls.size < OwnServer.MAX_CALLS && server.deployed) {
            // Fallback when VK refuses the automatic call: a link from the VK app.
            var manual by remember { mutableStateOf("") }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ArdttTextField(
                    value = manual, onValueChange = { manual = it },
                    label = "Ссылки на звонки", placeholder = "хеш1, хеш2…",
                    supportingText = "Можно несколько через запятую: ссылки или хеши",
                    singleLine = false, maxLines = 4,
                    modifier = Modifier.weight(1f),
                )
                ArdttButton(text = "Добавить", variant = ArdttButtonVariant.Tonal, size = ArdttButtonSize.Compact,
                    enabled = manual.isNotBlank() && busy == null,
                    onClick = {
                        val link = manual
                        act("manual", "Звонки добавлены и записаны во все ключи.") {
                            ServerActions.addManualCall(context, server, link).onSuccess { manual = "" }
                        }
                    })
            }
            Hint("Ссылку можно скопировать в приложении VK: «Звонки» → «Создать звонок» → «Скопировать ссылку».")
            // A call link copied in VK is offered on return to the app.
            var clip by remember { mutableStateOf<String?>(null) }
            val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            androidx.compose.runtime.DisposableEffect(owner, calls) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                    if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                        val text = runCatching {
                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                .primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                        }.getOrNull().orEmpty().trim()
                        // One or several links: offer them when at least one is new.
                        val hashes = if (text.contains("/call/join/")) {
                            text.split(Regex("[,;\\s]+")).map { com.wdtt.client.stripVkUrlStatic(it).trim() }.filter { it.length >= 8 }
                        } else emptyList()
                        clip = text.takeIf { hashes.any { it !in calls } }
                    }
                }
                owner.lifecycle.addObserver(obs)
                onDispose { owner.lifecycle.removeObserver(obs) }
            }
            clip?.let { link ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Ok.copy(alpha = 0.14f)).padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("В буфере обмена ссылки на звонки", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    ArdttButton(text = "Добавить", size = ArdttButtonSize.Compact, enabled = busy == null, onClick = {
                        clip = null
                        act("manual", "Звонки добавлены и записаны во все ключи.") { ServerActions.addManualCall(context, server, link) }
                    })
                }
            }
            ArdttButton(text = "Создать звонок в VK", variant = ArdttButtonVariant.Outlined, onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://vk.com/calls")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }, modifier = Modifier.fillMaxWidth())
        }
        if (calls.size < OwnServer.MAX_CALLS) {
            ArdttButton(
                text = when {
                    !vkSignedIn -> VkAccountText.SIGN_IN
                    calls.isEmpty() -> "Создать звонок VK"
                    else -> "Добавить страховочный звонок"
                },
                variant = if (calls.isEmpty()) ArdttButtonVariant.Primary else ArdttButtonVariant.Tonal,
                busy = busy == "add" || busy == "login",
                enabled = busy == null && server.deployed,
                onClick = {
                    val run = { act("add", "Звонок добавлен и записан во все ключи.") { ServerActions.addCall(context, server) } }
                    if (vkSignedIn) run() else signInThen(run)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ==================== WARP ====================

@Composable
private fun WarpSection(server: OwnServer) {
    val scope = rememberCoroutineScope()
    val haptics = LocalAppHaptics.current
    var status by remember(server.id) { mutableStateOf<WarpStatus?>(null) }
    var error by remember(server.id) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(server.id) {
        while (true) {
            AdminApi.warpStatus(server).onSuccess { status = it; error = null }.onFailure { error = it.message }
            delay(10_000)
        }
    }
    Section("WARP") {
        val st = status
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Cloudflare WARP", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
            com.wdtt.client.ui.components.control.LiteSwitch(
                checked = st?.enabled == true,
                enabled = st != null && !busy,
                onCheckedChange = { on ->
                    haptics.toggle(on)
                    busy = true
                    scope.launch {
                        AdminApi.setWarp(server, on).onSuccess { status = it; error = null }.onFailure { error = it.message }
                        busy = false
                    }
                },
            )
        }
        when {
            busy -> Hint("Подключение к WARP…")
            st == null -> Hint(error ?: "Загрузка…", if (error != null) Bad else Color.Unspecified)
            !st.enabled -> Hint("WARP выключен.\nТрафик всех клиентов выходит в интернет с IP сервера.")
            st.running && st.handshakeOk -> Hint("WARP подключён, адрес ${st.address}.\nЧерез WARP идёт трафик клиентов, у которых он включён: ${st.clients}.")
            st.running -> Hint("WARP запущен, соединение с Cloudflare устанавливается.")
            else -> Hint("WARP не запущен." + (if (st.error.isNotBlank()) "\n${st.error}" else ""), Bad)
        }
        Hint("WARP включается для каждого клиента отдельно в его карточке. Остальные клиенты выходят в интернет напрямую.")
        var testing by remember { mutableStateOf(false) }
        var testText by remember { mutableStateOf<String?>(null) }
        var testBad by remember { mutableStateOf(false) }
        testText?.let { Hint(it, if (testBad) Bad else Ok) }
        ArdttButton(text = "Проверить WARP", variant = ArdttButtonVariant.Outlined, busy = testing, enabled = !testing && st?.enabled == true, onClick = {
            testing = true
            scope.launch {
                AdminApi.warpTest(server).onSuccess { t ->
                    testBad = !t.ok
                    testText = (if (t.ok) "WARP работает: выход через Cloudflare, IP ${t.ip}" + (if (t.location.isNotBlank()) " (${t.location})" else "") + "."
                        else "WARP не работает: ${t.error.ifBlank { "нет ответа" }}.") +
                        "\nКлиентов с WARP: адресов ${t.wanted}, направлено через WARP: ${t.routed}." +
                        (if (t.wanted == 0) "\nАдреса появляются после первого подключения клиента." else "")
                }.onFailure { testBad = true; testText = it.message }
                testing = false
            }
        }, modifier = Modifier.fillMaxWidth())
    }
}

// ==================== Clients ====================

@Composable
private fun ClientsSection(server: OwnServer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var keys by remember(server.id) { mutableStateOf<List<ObsKey>?>(null) }
    var error by remember(server.id) { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    var diagKey by remember(server.id) { mutableStateOf("") }
    var filter by remember { mutableStateOf("all") }
    // Owner's order of clients (arrows in «Порядок» mode), kept on this phone.
    val lite = remember { com.wdtt.client.lite.LiteSettings(context) }
    val order by remember(server.id) { lite.keyOrder(server.id) }.collectAsState(emptyList())
    var reordering by remember { mutableStateOf(false) }

    LaunchedEffect(server.id, reload) {
        while (true) {
            AdminApi.listKeys(server).onSuccess { keys = it; error = null }.onFailure { error = it.message }
            if (diagKey.isBlank()) AdminApi.serverInfo(server).onSuccess { diagKey = it.diagKey }
            runCatching { ServerActions.autoBackup(context, server) }
            delay(10_000)
        }
    }

    Section("Клиенты") {
        ArdttButton(
            text = "Добавить клиента",
            enabled = server.deployed,
            onClick = { creating = true },
            modifier = Modifier.fillMaxWidth(),
        )
        if (server.calls.isEmpty()) Hint("Клиенты подключаются через VK Teams — звонок VK не нужен. При желании его можно добавить на вкладке «Звонки и WARP».")
        val list = keys?.let { all ->
            all.withIndex().sortedBy { (i, k) ->
                val pos = order.indexOf(keyOrderId(k.password))
                if (pos >= 0) pos.toLong() else Int.MAX_VALUE.toLong() + i
            }.map { it.value }
        }
        fun move(k: ObsKey, delta: Int) {
            val ids = list.orEmpty().map { keyOrderId(it.password) }.toMutableList()
            val from = ids.indexOf(keyOrderId(k.password))
            val to = (from + delta).coerceIn(0, ids.size - 1)
            if (from < 0 || from == to) return
            ids.add(to, ids.removeAt(from))
            scope.launch { lite.saveKeyOrder(server.id, ids) }
        }
        if (list != null && list.isNotEmpty()) {
            val online = list.count { ObsLinks.status(it) == KeyStatus.Online }
            Hint("Клиентов: ${list.size} · в сети: $online · через WARP: ${list.count { it.warp }}")
            ArdttChoiceChipRow(
                choices = listOf(ArdttChoice("all", "Все"), ArdttChoice("online", "В сети"), ArdttChoice("off", "Отключены")),
                selected = filter,
                onSelect = { filter = it },
            )
            if (list.size > 1) {
                ArdttButton(
                    text = if (reordering) "Готово" else "Изменить порядок",
                    variant = ArdttButtonVariant.Outlined, size = ArdttButtonSize.Compact,
                    onClick = { reordering = !reordering },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (reordering) Hint("Стрелками поднимайте и опускайте клиентов. Порядок хранится на этом телефоне.")
            }
        }
        when {
            list == null && error == null -> Hint("Загрузка…")
            list != null && list.isEmpty() -> Hint("Клиентов нет.")
        }
        error?.let { Hint(it, Bad) }
        list?.filter {
            when (filter) {
                "online" -> ObsLinks.status(it) == KeyStatus.Online
                "off" -> it.isDeactivated || ObsLinks.status(it) == KeyStatus.Expired
                else -> true
            }
        }?.forEach { k ->
            if (reordering && filter == "all") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { KeyRow(k) { opened = k.password } }
                    androidx.compose.material3.IconButton(onClick = { move(k, -1) }) {
                        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.KeyboardArrowUp, contentDescription = "Выше")
                    }
                    androidx.compose.material3.IconButton(onClick = { move(k, 1) }) {
                        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.KeyboardArrowDown, contentDescription = "Ниже")
                    }
                }
            } else {
                KeyRow(k) { opened = k.password }
            }
        }
    }

    if (creating) {
        CreateClientDialog(
            onDismiss = { creating = false },
            onCreate = { label, days, devices, password, warp, done ->
                scope.launch {
                    ServerActions.createClient(server, label, days, devices, password, warp)
                        .onSuccess { k -> creating = false; reload++; opened = k.password }
                        .onFailure { done(it.message ?: "Ошибка") }
                }
            },
        )
    }
    opened?.let { pass ->
        val key = keys?.firstOrNull { it.password == pass }
        if (key != null) {
            KeySheet(server, key, diagKey, onDismiss = { opened = null }, onChanged = { newPass ->
                if (newPass != null) opened = newPass
                reload++
            })
        } else if (keys != null) {
            // The list reloads after a create or rename; keep waiting for one round.
            LaunchedEffect(pass) { delay(1500); AdminApi.listKeys(server).onSuccess { keys = it } }
        }
    }
}

/** 2.2.71: число обрывов из строки сводки телефона («… · обрывов 35 · …»). */
internal object KeyDrops {
    private val re = Regex("""обрывов\s+(\d+)""")
    fun of(report: String): Int = re.find(report)?.groupValues?.get(1)?.toIntOrNull() ?: 0
}

/** Stable id of a client for the saved order; the password itself is not stored. */
private fun keyOrderId(password: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(password.toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }

@Composable
private fun KeyRow(k: ObsKey, onClick: () -> Unit) {
    val st = ObsLinks.status(k)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(10.dp).clip(RoundedCornerShape(50)).background(st.color()))
        // The name gets the whole width (status moved below it); the subscription
        // date and WARP are on the second line, devices and traffic on the third.
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                k.label.ifBlank { "Без названия" },
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (k.expiresAt > 0) "до ${dateText(k.expiresAt)}" else "без срока",
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    if (k.warp) "· WARP" else "· без WARP",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (k.warp) Color(0xFFF38020) else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                ArdttStatusChip(st.text, st.color())
            }
            // 2.2.71: потоки сейчас и обрывы из последних сводок телефонов (сервер 2.2.71+).
            val streams = k.devices.sumOf { it.streams }
            val drops = k.devices.sumOf { KeyDrops.of(it.report) }
            Text(
                "устройств ${k.deviceIds.size}/${k.maxDevices} · ${bytes(k.downBytes + k.upBytes)}" +
                    (if (streams > 0) " · потоков $streams" else "") +
                    (if (k.devices.any { it.report.isNotBlank() }) " · обрывов $drops" else "") +
                    (k.devices.mapNotNull { it.lossPct }.maxOrNull()?.let { " · потери %.1f %%".format(it) } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private val DAY_CHOICES = listOf(7, 30, 90, 365)
private val PASSWORD_RE = Regex("^[A-Za-z0-9._-]{6,64}$")

@Composable
private fun CreateClientDialog(onDismiss: () -> Unit, onCreate: (String, Int, Int, String, Boolean, (String) -> Unit) -> Unit) {
    var label by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var days by remember { mutableStateOf(30) }
    var devices by remember { mutableStateOf(1) }
    var warp by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val passOk = password.isBlank() || PASSWORD_RE.matches(password)
    ArdttDialog(
        title = "Новый клиент",
        onDismissRequest = onDismiss,
        confirmAction = ArdttDialogAction("Добавить", enabled = !busy && label.isNotBlank() && passOk, onClick = {
            busy = true; error = null
            onCreate(label, days, devices, password, warp) { busy = false; error = it }
        }),
        dismissAction = ArdttDialogAction("Отмена", onClick = onDismiss),
    ) {
        ArdttTextField(value = label, onValueChange = { label = it }, label = "Имя клиента", placeholder = "Например, Мама")
        ArdttTextField(
            value = password, onValueChange = { password = it.trim() }, label = "Пароль (необязательно)",
            placeholder = "Создаётся автоматически",
            supportingText = if (passOk) "6–64 символа: латиница, цифры, . _ -" else "Пароль: 6–64 символа, латиница, цифры, . _ -",
            isError = !passOk,
        )
        Text("Срок", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DAY_CHOICES.forEach { d -> ArdttChoiceChip(label = SubscriptionText.days(d.toLong()), selected = d == days, enabled = true, onClick = { days = d }, modifier = Modifier.weight(1f)) }
        }
        Text("Устройств", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 2, 3, 5).forEach { n -> ArdttChoiceChip(label = n.toString(), selected = n == devices, enabled = true, onClick = { devices = n }, modifier = Modifier.weight(1f)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Через WARP", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            com.wdtt.client.ui.components.control.LiteSwitch(checked = warp, onCheckedChange = { warp = it })
        }
        Text(
            if (warp) "Трафик клиента выходит в интернет через Cloudflare WARP." else "Трафик клиента выходит в интернет с IP сервера.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (busy) Text("Создание клиента…", style = MaterialTheme.typography.bodySmall)
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Bad) }
    }
}

/**
 * What a device is when it never reported its model (other clients send only an ID):
 * iOS apps send a UUID, Android apps the 16-hex ANDROID_ID.
 */
internal fun guessDevice(id: String): Pair<String, String> = when {
    Regex("^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$").matches(id) ->
        "iPhone или iPad" to "другое приложение (VK Proxy и т. п.)"
    Regex("^[0-9a-fA-F]{16}$").matches(id) -> "Android" to "другое приложение (qWDTT и т. п.)"
    else -> "Другое устройство" to "другое приложение"
}

/** Each device of the key on its own line: model, online or last seen, traffic, unbind. */
@Composable
private fun KeyDevices(server: OwnServer, key: ObsKey, onUnbind: (String) -> Unit, onRename: (String, String) -> Unit) {
    var wanted by remember(key.password) { mutableStateOf(false) }
    var digests by remember(key.password) { mutableStateOf<Map<String, ReportDigest.Device>?>(null) }
    var loadError by remember(key.password) { mutableStateOf<String?>(null) }
    LaunchedEffect(wanted) {
        if (!wanted || digests != null) return@LaunchedEffect
        AdminApi.reports(server).fold(
            { text -> digests = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { ReportDigest.parse(text) } },
            { loadError = "Отчёты не загрузились: ${it.message}" },
        )
    }
    var renaming by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val thisDevice = remember { com.wdtt.client.lite.ProfileStatusClient.deviceId(context) }
    val ids = key.deviceIds.filter { it.isNotBlank() && it != "multi" }
    if (ids.isEmpty()) return
    val byId = key.devices.associateBy { it.id }
    Text("Устройства ключа", style = MaterialTheme.typography.titleSmall)
    ids.forEachIndexed { i, id ->
        val d = byId[id]
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            androidx.compose.foundation.layout.Box(
                Modifier.size(10.dp).background(if (d?.online == true) Ok else Idle, androidx.compose.foundation.shape.CircleShape)
            )
            Column(Modifier.weight(1f)) {
                val guess = guessDevice(id)
                val name = d?.name?.takeIf { it.isNotBlank() } ?: guess.first
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        name + if (id == thisDevice) " · это устройство" else "",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    androidx.compose.material3.IconButton(onClick = { renaming = id }, modifier = Modifier.size(32.dp)) {
                        androidx.compose.material3.Icon(
                            androidx.compose.material.icons.Icons.Outlined.Edit, contentDescription = "Переименовать устройство",
                            modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // Renamed: the model (or the guess) stays visible under the name.
                if (d != null && d.custom.isNotBlank()) {
                    Text(
                        d.model.ifBlank { guess.first },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val seen = when {
                    d == null -> "сведения появятся после обновления сервера"
                    d.online -> "в сети"
                    d.lastSeen > 0 -> "был в сети ${java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale("ru")).format(java.util.Date(d.lastSeen * 1000))}"
                    else -> "ещё не подключалось"
                }
                val traffic = d?.let { " · ↓ ${bytes(it.downBytes)} · ↑ ${bytes(it.upBytes)}" }.orEmpty()
                val app = d?.app?.takeIf { it.isNotBlank() }?.let { " · ОБС $it" }
                    ?: if (d?.model.isNullOrBlank() && id != thisDevice) " · ${guess.second}" else ""
                Text(seen + traffic + app, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                // 2.2.71: живые потоки и последняя сводка телефона (сервер 2.2.71+).
                if (d != null && d.streams > 0) {
                    val via = when (d.mode) {
                        "raw" -> " · через RAW"
                        "wg" -> " · через WireGuard"
                        else -> ""
                    }
                    Text("потоков сейчас: ${d.streams}$via", style = MaterialTheme.typography.bodySmall, color = Ok)
                }
                // 2.2.71: что телефон сам видит (раз в минуту): TCP/UDP и потери к серверу.
                if (d != null && d.liveAt > 0) {
                    val loss = d.lossPct
                    Text(
                        "у клиента: TCP ${d.liveTcp} · UDP ${d.liveUdp}" +
                            (if (d.liveDirect > 0) " · напрямую ${d.liveDirect}" else "") +
                            (loss?.let { " · потери %.1f %%".format(it) } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (loss != null && loss >= 3.0) Bad else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // 3.0.1: сеть, оператор и белые списки телефона.
                    val net = when (d.liveNet) { "cell" -> "мобильная"; "wifi" -> "Wi‑Fi"; "other" -> "другая"; else -> "" }
                    val wl = when (d.whitelist) { "yes" -> "белые списки"; "no" -> "без белых списков"; else -> "" }
                    val line = listOf(net, d.operator, wl).filter { it.isNotBlank() }.joinToString(" · ")
                    if (line.isNotEmpty()) {
                        Text(
                            "сеть: $line",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (d.whitelist == "yes") MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (d != null && d.report.isNotBlank()) {
                    DeviceFailures(d, digests?.get(ReportDigest.key(key.label, d.model)), digests != null, loadError) { wanted = true }
                }
            }
            ArdttButton(text = "Отвязать", variant = ArdttButtonVariant.Tonal, size = ArdttButtonSize.Compact, onClick = { onUnbind(id) })
        }
    }
    renaming?.let { id ->
        val d = byId[id]
        var text by remember(id) { mutableStateOf(d?.custom.orEmpty()) }
        val fallback = d?.model?.takeIf { it.isNotBlank() } ?: guessDevice(id).first
        com.wdtt.client.ui.components.surface.ArdttDialog(
            title = "Имя устройства",
            onDismissRequest = { renaming = null },
            confirmAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Сохранить", onClick = {
                onRename(id, text); renaming = null
            }),
            dismissAction = com.wdtt.client.ui.components.surface.ArdttDialogAction("Отмена", onClick = { renaming = null }),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Например «iPhone мамы». Видно только вам. Пустое поле вернёт подпись «$fallback».",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.OutlinedTextField(
                    value = text, onValueChange = { text = it.take(40) }, singleLine = true,
                    placeholder = { Text(fallback) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** Сбои телефона за сутки понятными словами; свёрнуто, разбор грузится при раскрытии. */
@Composable
internal fun DeviceFailures(d: ObsDevice, digest: ReportDigest.Device?, loaded: Boolean, error: String?, onOpen: () -> Unit) {
    var open by androidx.compose.runtime.saveable.rememberSaveable(d.id) { mutableStateOf(false) }
    val short = d.report.split(" · ").filter { it.startsWith("сбоев связи") || it.startsWith("обрывов") || it.startsWith("без связи") }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 36.dp)
                .clickable(role = androidx.compose.ui.semantics.Role.Button) { open = !open; if (open) onOpen() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "За сутки: ${short.joinToString(" · ").ifEmpty { "отчёт получен" }}",
                style = MaterialTheme.typography.bodySmall,
                color = if (KeyDrops.of(d.report) > 5) Bad else muted,
                modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.Icon(
                if (open) androidx.compose.material.icons.Icons.Outlined.KeyboardArrowUp else androidx.compose.material.icons.Icons.Outlined.KeyboardArrowDown,
                contentDescription = if (open) "Свернуть сбои" else "Развернуть сбои",
                tint = muted,
            )
        }
        androidx.compose.animation.AnimatedVisibility(open) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when {
                    digest != null -> {
                        if (digest.causes.isEmpty()) Text("Сбоев связи в отчёте нет.", style = MaterialTheme.typography.bodySmall, color = muted)
                        digest.causes.forEach { c ->
                            Column {
                                Text("${c.title} — ${c.count}", style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold))
                                Text(c.advice, style = MaterialTheme.typography.bodySmall, color = muted)
                            }
                        }
                        if (digest.restricted) Text("Работа в фоне ограничена — снять ограничение.", style = MaterialTheme.typography.bodySmall, color = Bad)
                        Text("Отчёт телефона ${digest.date} UTC, ОБС ${digest.version}", style = MaterialTheme.typography.labelSmall, color = muted)
                    }
                    error != null -> Text(error, style = MaterialTheme.typography.bodySmall, color = Bad)
                    loaded -> Text("Подробного отчёта этого телефона нет.", style = MaterialTheme.typography.bodySmall, color = muted)
                    else -> Text("Загружаю отчёт…", style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
        }
    }
}

@Composable
private fun KeySheet(server: OwnServer, key: ObsKey, diagKey: String, onDismiss: () -> Unit, onChanged: (newPassword: String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalAppHaptics.current
    var note by remember { mutableStateOf<String?>(null) }
    var noteBad by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var newPassword by remember(key.password) { mutableStateOf("") }
    var renamingKey by remember { mutableStateOf(false) }
    var shownLabel by remember(key.password, key.label) { mutableStateOf(key.label) }
    val wdtt = ObsLinks.wdtt(server, key)
    val st = ObsLinks.status(key)

    fun act(ok: String, block: suspend () -> kotlin.Result<*>, newPass: String? = null) {
        scope.launch {
            block().onSuccess { note = ok; noteBad = false; haptics.perform(Haptic.Confirm); onChanged(newPass) }
                .onFailure { note = it.message; noteBad = true; haptics.perform(Haptic.Reject) }
        }
    }

    ArdttBottomSheet(onDismissRequest = onDismiss, maxHeightFraction = 0.95f) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(shownLabel.ifBlank { "Без названия" }, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f, fill = false))
            androidx.compose.material3.IconButton(onClick = { renamingKey = true }, modifier = Modifier.size(36.dp)) {
                androidx.compose.material3.Icon(
                    androidx.compose.material.icons.Icons.Outlined.Edit, contentDescription = "Переименовать клиента",
                    modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.weight(1f))
            ArdttStatusChip(st.text, st.color())
        }
        val qr = rememberQrCode(wdtt)
        qr.bitmap?.let { ArdttQrCode(it, modifier = Modifier.padding(horizontal = 40.dp)) }
        val link = wdtt
        ArdttCopyRow(label = "Ключ", value = link, onCopy = { copy(context, "ОБС", link); note = "Ключ скопирован."; noteBad = false }, onShare = { share(context, link) })

        ArdttInlineFactRow("Срок", if (key.expiresAt > 0) "до ${dateText(key.expiresAt)}" else "без срока")
        ArdttInlineFactRow("Устройства", "${key.deviceIds.size} из ${key.maxDevices} · в сети ${key.activeDevices}")
        ArdttInlineFactRow("Трафик", "↓ ${bytes(key.downBytes)} · ↑ ${bytes(key.upBytes)}")
        if (key.quotaBytes > 0) {
            ArdttInlineFactRow("Израсходовано", "${bytes(key.quotaUsed)} из ${bytes(key.quotaBytes)}")
            if (key.quotaUsed >= key.quotaBytes) Hint("Лимит трафика израсходован: клиент не подключается.", Bad)
        }
        KeyDevices(server, key, onUnbind = { id ->
            act("Устройство отвязано.\nЕго место свободно для другого устройства.", { AdminApi.unbindDevice(server, key.password, id) })
        }, onRename = { id, name ->
            act(if (name.isBlank()) "Имя устройства сброшено." else "Устройство переименовано.", {
                AdminApi.setDeviceName(server, key.password, id, name).recoverCatching { e ->
                    throw IllegalStateException(
                        if (e.message.orEmpty().startsWith("Версия сервера")) "Нажмите «Обновить сервер»: старая версия сервера не умеет переименовывать устройства."
                        else e.message,
                    )
                }
            })
        })
        ArdttInlineFactRow("Звонков VK", ObsLinks.hashes(server, key).split(',').count { it.isNotBlank() }.toString())

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Через WARP", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                Text(
                    if (key.warp) "Трафик выходит через Cloudflare WARP." else "Трафик выходит напрямую с IP сервера.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            com.wdtt.client.ui.components.control.LiteSwitch(checked = key.warp, onCheckedChange = { on ->
                act(if (on) "WARP для клиента включён.\nНовые соединения клиента идут через WARP; переподключение клиента обновит все." else "WARP для клиента выключен.", {
                    val r = AdminApi.updateKey(server, key.password, warp = on)
                    // WARP of a client works only while WARP runs on the server: turn it on too.
                    if (on && r.isSuccess) {
                        val st = AdminApi.warpStatus(server).getOrNull()
                        if (st != null && !st.enabled) AdminApi.setWarp(server, true).onFailure { return@act kotlin.Result.failure<Unit>(IllegalStateException("WARP на сервере не включился: ${it.message}")) }
                    }
                    r
                })
            })
        }
        if (key.warp) {
            var warpState by remember { mutableStateOf<WarpStatus?>(null) }
            LaunchedEffect(key.password) { warpState = AdminApi.warpStatus(server).getOrNull() }
            warpState?.let { ws ->
                when {
                    !ws.enabled -> Hint("WARP на сервере выключен: трафик клиента идёт напрямую. Включите его во вкладке «Звонки и WARP».", Warn)
                    !ws.running || !ws.handshakeOk -> Hint("WARP на сервере не подключён к Cloudflare. Проверьте его во вкладке «Звонки и WARP».", Warn)
                    else -> {}
                }
            }
        }

        Text("Продлить на", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DAY_CHOICES.forEach { d ->
                ArdttChoiceChip(label = SubscriptionText.days(d.toLong()), selected = false, enabled = true, onClick = {
                    act("Срок ключа обновлён.", { AdminApi.updateKey(server, key.password, days = d) })
                }, modifier = Modifier.weight(1f))
            }
        }
        Text("Устройств", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 2, 3, 5).forEach { n ->
                ArdttChoiceChip(label = n.toString(), selected = n == key.maxDevices, enabled = true, onClick = {
                    act("Число устройств изменено.", { AdminApi.updateKey(server, key.password, maxDevices = n) })
                }, modifier = Modifier.weight(1f))
            }
        }

        Text("Лимит трафика, ГБ", style = MaterialTheme.typography.titleSmall)
        if (!key.limitsSupported) {
            Hint("Лимиты трафика и скорости работают после «Обновить сервер».")
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0, 10, 50, 100, 500).forEach { gb ->
                    ArdttChoiceChip(label = if (gb == 0) "Нет" else gb.toString(), selected = key.quotaBytes == gb * (1L shl 30), enabled = true, onClick = {
                        act("Лимит трафика изменён.", { AdminApi.updateKey(server, key.password, quotaGb = gb) })
                    }, modifier = Modifier.weight(1f))
                }
            }
            if (key.quotaBytes > 0) {
                ArdttButton(text = "Обнулить расход", variant = ArdttButtonVariant.Tonal, size = ArdttButtonSize.Compact, onClick = {
                    act("Отсчёт лимита начат заново.", { AdminApi.updateKey(server, key.password, resetQuota = true) })
                })
            }
            Text("Скорость, Мбит/с", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0, 5, 10, 20, 50).forEach { mbit ->
                    ArdttChoiceChip(label = if (mbit == 0) "Нет" else mbit.toString(), selected = key.speedMbit == mbit, enabled = true, onClick = {
                        act("Скорость изменена.", { AdminApi.updateKey(server, key.password, speedMbit = mbit) })
                    }, modifier = Modifier.weight(1f))
                }
            }
        }

        Text("Пароль", style = MaterialTheme.typography.titleSmall)
        val passOk = PASSWORD_RE.matches(newPassword)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ArdttTextField(
                value = newPassword, onValueChange = { newPassword = it.trim() },
                label = "Новый пароль", placeholder = "6–64 символа",
                isError = newPassword.isNotEmpty() && !passOk,
                modifier = Modifier.weight(1f),
            )
            ArdttButton(text = "Сменить", variant = ArdttButtonVariant.Tonal, size = ArdttButtonSize.Compact, enabled = passOk, onClick = {
                val p = newPassword
                act("Пароль изменён.\nКлиенту нужно отправить новый ключ.", { AdminApi.renameKey(server, key.password, p) }, newPass = p)
            })
        }
        Text("После смены пароля старый ключ перестаёт работать.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        note?.let { Hint(it, if (noteBad) Bad else Color.Unspecified) }
        if (key.deviceIds.isNotEmpty()) {
            ArdttButton(text = "Отвязать устройства", variant = ArdttButtonVariant.Outlined, onClick = {
                act("Устройства отвязаны.", {
                    var last: kotlin.Result<ObsKey> = kotlin.Result.success(key)
                    for (id in key.deviceIds) last = AdminApi.unbindDevice(server, key.password, id)
                    last
                })
            }, modifier = Modifier.fillMaxWidth())
        }
        ArdttButton(text = "Добавить на это устройство", variant = ArdttButtonVariant.Outlined, onClick = {
            scope.launch { ServerActions.addKeyAsProfile(context, server, key); note = "Профиль добавлен."; noteBad = false }
        }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ArdttButton(
                text = if (key.isDeactivated) "Включить" else "Отключить", variant = ArdttButtonVariant.Outlined,
                onClick = { act(if (key.isDeactivated) "Клиент включён." else "Клиент отключён.", { AdminApi.setActive(server, key.password, key.isDeactivated) }) },
                modifier = Modifier.weight(1f),
            )
            ArdttButton(text = "Удалить", variant = ArdttButtonVariant.Danger, onClick = { confirmDelete = true }, modifier = Modifier.weight(1f))
        }
    }
    if (renamingKey) {
        var text by remember { mutableStateOf(shownLabel) }
        ArdttDialog(
            title = "Имя клиента",
            onDismissRequest = { renamingKey = false },
            confirmAction = ArdttDialogAction("Сохранить", enabled = text.isNotBlank(), onClick = {
                val name = text.trim()
                renamingKey = false
                act("Клиент переименован.", {
                    AdminApi.updateKey(server, key.password, label = name).onSuccess { shownLabel = name }
                })
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { renamingKey = false }),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Например «Мама» или «Офис». Ключ и пароль не меняются, клиенту ничего отправлять не нужно.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.OutlinedTextField(
                    value = text, onValueChange = { text = it.take(40) }, singleLine = true,
                    placeholder = { Text("Имя клиента") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
    if (confirmDelete) {
        ArdttDialog(
            title = "Удалить клиента?",
            onDismissRequest = { confirmDelete = false },
            confirmAction = ArdttDialogAction("Удалить", destructive = true, onClick = {
                confirmDelete = false
                scope.launch {
                    AdminApi.deleteKey(server, key.password).onSuccess { onChanged(null); onDismiss() }.onFailure { note = it.message; noteBad = true }
                }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { confirmDelete = false }),
        ) { Text("Ключ перестанет работать на всех устройствах клиента.", style = MaterialTheme.typography.bodyMedium) }
    }
}

/** DNS the server gives its clients: a preset or own addresses. */
@Composable
private fun ServerDnsChoice(dns: String, onChange: (String) -> Unit) {
    val normalized = SettingsStore.parseIpv4List(dns).joinToString(",")
    val presetId = when (normalized) {
        SettingsStore.DEFAULT_SERVER_DNS -> "default"
        else -> SettingsStore.DNS_PRESETS.firstOrNull { it.servers.joinToString(",") == normalized }?.id
    }
    var custom by remember { mutableStateOf(presetId == null) }
    val selected = if (custom) "custom" else presetId ?: "custom"
    Text("DNS для клиентов", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
    val choices = listOf(ArdttChoice("default", "Стандартный"), ArdttChoice("custom", "Свой")) +
        SettingsStore.DNS_PRESETS.map { ArdttChoice(it.id, it.title) }
    choices.chunked(3).forEach { row ->
        ArdttChoiceChipRow(choices = row, selected = selected, onSelect = { id ->
            when (id) {
                "custom" -> custom = true
                "default" -> { custom = false; onChange(SettingsStore.DEFAULT_SERVER_DNS) }
                else -> { custom = false; onChange(SettingsStore.DNS_PRESETS.first { it.id == id }.servers.joinToString(",")) }
            }
        })
    }
    if (custom) {
        var text by remember { mutableStateOf(dns.replace(",", ", ")) }
        ArdttTextField(
            value = text,
            onValueChange = { v -> text = v; onChange(v) },
            label = "Адреса DNS", placeholder = "1.1.1.1, 8.8.8.8",
            isError = SettingsStore.parseIpv4List(text).isEmpty(),
        )
    }
    val list = SettingsStore.parseIpv4List(dns)
    Hint(
        if (list.isEmpty()) "Введите IPv4-адреса через запятую."
        else "Клиенты получат DNS ${list.joinToString(", ")}. Каждый клиент может выбрать свой DNS в настройках приложения. Новый DNS применится после установки или переустановки."
    )
    Hint(SettingsStore.dnsGuide("Стандартный — Cloudflare и Google вместе, подходит большинству"))
}

// ==================== Backup ====================

@Composable
private fun BackupSection(server: OwnServer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalAppHaptics.current
    var note by remember { mutableStateOf<String?>(null) }
    var noteBad by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var pickLocal by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<String?>(null) }
    var backups by remember { mutableStateOf(ServerActions.localBackups(context)) }

    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) scope.launch {
            runCatching { ServerActions.readBackupUri(context, uri) }
                .onSuccess { pendingRestore = it }
                .onFailure { note = it.message; noteBad = true }
        }
    }

    Section("Резервная копия") {
        Hint("Копия хранит всех клиентов с паролями, сроками и устройствами.\nНа новом сервере клиенты продолжают работать со своими паролями.")
        val own = backups.firstOrNull { it.file.name == "${server.id}.json" }
        own?.let {
            ArdttInlineFactRow("Копия в приложении", SimpleDateFormat("d MMM, HH:mm", Locale("ru")).format(Date(it.createdAt * 1000)) + " · клиентов ${it.keys}")
        }
        note?.let { Hint(it, if (noteBad) Bad else Color.Unspecified) }
        ArdttButton(text = "Сохранить копию в Загрузки", variant = ArdttButtonVariant.Tonal, busy = busy, enabled = !busy, onClick = {
            busy = true
            scope.launch {
                ServerActions.backupToDownloads(context, server)
                    .onSuccess { note = "Копия сохранена: $it\nВ файле есть пароли клиентов: храните его в надёжном месте."; noteBad = false; haptics.perform(Haptic.Confirm) }
                    .onFailure { note = it.message; noteBad = true; haptics.perform(Haptic.Reject) }
                backups = ServerActions.localBackups(context)
                busy = false
            }
        }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ArdttButton(text = "Из файла", variant = ArdttButtonVariant.Outlined, enabled = !busy && server.deployed, onClick = {
                picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            }, modifier = Modifier.weight(1f))
            ArdttButton(text = "Из приложения", variant = ArdttButtonVariant.Outlined, enabled = !busy && server.deployed && backups.isNotEmpty(), onClick = {
                backups = ServerActions.localBackups(context); pickLocal = true
            }, modifier = Modifier.weight(1f))
        }
        Hint("Перенос: установите новый сервер и восстановите на нём копию.\nЕсли адрес сервера изменился, клиентам нужно отправить новые ключи. Чтобы ключи не менялись, укажите вместо IP доменное имя и перенаправьте его на новый сервер.")
    }

    if (pickLocal) {
        ArdttDialog(
            title = "Копии в приложении",
            onDismissRequest = { pickLocal = false },
            dismissAction = ArdttDialogAction("Отмена", onClick = { pickLocal = false }),
        ) {
            backups.forEach { b ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { pickLocal = false; pendingRestore = b.file.readText() }.padding(14.dp),
                ) {
                    Column {
                        Text(b.serverTitle.ifBlank { b.host }, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${b.host} · клиентов ${b.keys} · " + SimpleDateFormat("d MMM yyyy, HH:mm", Locale("ru")).format(Date(b.createdAt * 1000)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    pendingRestore?.let { json ->
        ArdttDialog(
            title = "Восстановить копию?",
            onDismissRequest = { pendingRestore = null },
            confirmAction = ArdttDialogAction("Восстановить", destructive = true, enabled = !busy, onClick = {
                busy = true
                ServerActions.appScope.launch {
                    ServerActions.restore(context, server, json)
                        .onSuccess { (_, n) -> note = "Восстановлено клиентов: $n."; noteBad = false; haptics.perform(Haptic.Confirm) }
                        .onFailure { note = it.message; noteBad = true; haptics.perform(Haptic.Reject) }
                    busy = false
                    pendingRestore = null
                }
            }),
            dismissAction = ArdttDialogAction("Отмена", onClick = { pendingRestore = null }),
        ) {
            Text(
                if (busy) "Восстановление и перезапуск сервера…"
                else "Клиенты на сервере ${server.title} будут заменены клиентами из копии.\nСервер перезапустится.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** 2.2.71: сводка сверху вкладки «Сервер»: загрузка, трафик, ключи; обновляется раз в 10 с. */

/** Что известно о телефоне за сутки: белые списки, причины сбоев и сами сбои. */
internal fun dropDetails(report: String, digest: ReportDigest.Device?, loaded: Boolean, failed: Boolean): List<String> = buildList {
    if (report.isBlank()) { add("Отчёт с телефона ещё не приходил."); return@buildList }
    val parts = report.split(" · ")
    fun value(name: String) = parts.firstOrNull { it.startsWith("$name ") }?.removePrefix("$name ")
    value("в белых списках")?.let { add(if (it == "0 с") "Белые списки за сутки: не было" else "Белые списки за сутки: были, $it") }
    value("без связи")?.let { add("Без связи за сутки: $it") }
    parts.firstOrNull { it.startsWith("маршрут: ") }?.let { add(it.replaceFirstChar(Char::uppercase)) }
    when {
        digest != null -> {
            if (digest.causes.isEmpty()) add("Сбоев связи в отчёте нет.")
            digest.causes.forEach { add("${it.title} — ${it.count}. ${it.advice}") }
            digest.episodes.forEach { add(it) }
        }
        failed -> add("Разбор отчёта не загрузился.")
        !loaded -> add("Загружаю разбор…")
        else -> add("Подробного отчёта на сервере нет.")
    }
}

/** 3.0.7: список по нажатию на плитку. */
@Composable
internal fun TileDialog(
    title: String,
    rows: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onReset: (() -> Unit)? = null,
    /** Подробности строки; null — плитки не раскрываются. */
    details: ((Int) -> List<String>)? = null,
    initialOpen: Int = -1,
) {
    var open by remember(title) { mutableStateOf(initialOpen) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (rows.isEmpty()) Text("Пусто", color = MaterialTheme.colorScheme.onSurfaceVariant)
                rows.forEachIndexed { i, (name, value) ->
                    // Каждый клиент — в своей плитке, чтобы список не сливался.
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                            .then(if (details != null) Modifier.clickable { open = if (open == i) -1 else i } else Modifier)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(name, style = MaterialTheme.typography.bodyMedium)
                        Text(value + if (details == null) "" else if (open == i) "  ▴" else "  ▾", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (details != null && open == i) details(i).forEach {
                            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Закрыть") } },
        dismissButton = onReset?.let { reset -> { androidx.compose.material3.TextButton(onClick = reset) { Text("Сбросить счётчик") } } },
    )
}

/** 2.2.71: ключей, в сети, потоков сейчас, трафик и обрывы из сводок телефонов. */
@Composable
internal fun KeysSummary(
    keys: List<ObsKey>,
    info: ServerInfo? = null,
    serverId: String = "",
    reports: suspend () -> String? = { null },
) {
    val p = com.wdtt.client.ui.minimal.Mini.palette()
    val online = remember(keys) { keys.count { ObsLinks.status(it) == KeyStatus.Online } }
    val streams = remember(keys) { keys.sumOf { k -> k.devices.sumOf { it.streams } } }
    // Что раскрыто по нажатию на плитку: «apps», «online» или «drops».
    var sheet by remember { mutableStateOf<String?>(null) }
    var resetTick by remember(serverId) { mutableStateOf(0) }
    val context = LocalContext.current
    val named = remember(keys) {
        keys.flatMap { k ->
            k.devices.map { d ->
                val device = d.custom.ifBlank { d.name }.ifBlank { d.model }.ifBlank { "устройство" }
                Triple("${k.password.hashCode()}:${d.id}", "${k.label.ifBlank { "Без названия" }} · $device", d)
            }
        }
    }
    val deviceDrops = remember(keys, resetTick) {
        com.wdtt.client.servers.DropCounter.apply(context, serverId, named.associate { it.first to KeyDrops.of(it.third.report) })
    }
    // Разбор отчётов телефонов: грузится, когда открыли «Потоки и обрывы».
    var digests by remember(serverId) { mutableStateOf<Map<String, ReportDigest.Device>?>(null) }
    var digestsFailed by remember(serverId) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(sheet, serverId) {
        if (sheet != "drops") return@LaunchedEffect
        digestsFailed = false
        val text = reports()
        if (text == null) digestsFailed = true
        else digests = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { ReportDigest.parse(text) }
    }
    val labels = remember(keys) {
        keys.flatMap { k -> k.devices.map { "${k.password.hashCode()}:${it.id}" to k.label } }.toMap()
    }
    val resetAt = remember(serverId, resetTick) { com.wdtt.client.servers.DropCounter.resetAt(context, serverId) }
    val sinceReset = resetAt > 0 && System.currentTimeMillis() - resetAt < 24 * 3600_000L
    val drops = deviceDrops.values.sum()
    val tile = { name: String ->
        Modifier.clip(RoundedCornerShape(20.dp)).clickable(onClickLabel = "Показать список") { sheet = name }
    }
    val reported = remember(keys) { keys.any { k -> k.devices.any { it.report.isNotBlank() } } }
    val traffic = remember(keys) { keys.sumOf { it.downBytes + it.upBytes } }
    // Версии приложения на устройствах: сколько уже на этой (последней) версии.
    val latest = com.wdtt.client.BuildConfig.VERSION_NAME
    val apps = keys.flatMap { k -> k.devices.mapNotNull { d -> d.app.takeIf { it.isNotBlank() } } }
    val updated = apps.count { it == latest }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (info != null) {
            com.wdtt.client.ui.minimal.MCard(Modifier.fillMaxWidth()) {
                com.wdtt.client.ui.minimal.MLabel("Сервер сейчас")
                val cpu = info.cpuPercent.coerceIn(0.0, 100.0)
                com.wdtt.client.ui.minimal.MMeter("Процессор · ${info.cpuCores} ядер", "%.0f %%".format(cpu), (cpu / 100).toFloat(), accent = cpu >= 80)
                if (info.memTotal > 0) {
                    val used = (info.memTotal - info.memAvailable).coerceAtLeast(0)
                    val frac = used.toFloat() / info.memTotal
                    com.wdtt.client.ui.minimal.MMeter("Память", "${bytes(used)} из ${bytes(info.memTotal)}", frac, accent = frac >= 0.9f)
                }
                if (info.diskTotal > 0) {
                    val used = (info.diskTotal - info.diskFree).coerceAtLeast(0)
                    com.wdtt.client.ui.minimal.MMeter("Диск", "${bytes(used)} из ${bytes(info.diskTotal)}", used.toFloat() / info.diskTotal)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                com.wdtt.client.ui.minimal.MCard(Modifier.weight(1f)) {
                    com.wdtt.client.ui.minimal.MLabel("Трафик сервера")
                    // За всё время, если сервер считает; иначе — с запуска службы.
                    val all = (info.totalUp + info.totalDown).takeIf { it > 0 } ?: (info.bytesUp + info.bytesDown)
                    com.wdtt.client.ui.minimal.MBig(bytes(all), size = 26.sp)
                    Text(
                        if (info.monthUp + info.monthDown > 0) "за месяц ${bytes(info.monthUp + info.monthDown)}" else "с запуска службы",
                        color = p.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    )
                }
                com.wdtt.client.ui.minimal.MCard(Modifier.weight(1f).then(tile("apps"))) {
                    com.wdtt.client.ui.minimal.MLabel("Обновились ›")
                    com.wdtt.client.ui.minimal.MBig(if (apps.isEmpty()) "0" else "$updated/${apps.size}", size = 26.sp)
                    Text("до версии $latest", color = if (apps.isNotEmpty() && updated == apps.size) p.ok else p.muted,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.wdtt.client.ui.minimal.MCard(Modifier.weight(1f).then(tile("online"))) {
                com.wdtt.client.ui.minimal.MLabel("Ключи ›")
                com.wdtt.client.ui.minimal.MBig("${keys.size}", size = 26.sp)
                Text("в сети $online", color = if (online > 0) p.ok else p.muted, style = MaterialTheme.typography.bodySmall)
            }
            com.wdtt.client.ui.minimal.MCard(Modifier.weight(1f).then(tile("drops"))) {
                // 3.0.1: «потоки / обрывы» — потоки сейчас чёрным, обрывы за сутки красным.
                com.wdtt.client.ui.minimal.MLabel(if (reported) "Потоки / обрывы ›" else "Потоков сейчас ›")
                Text(
                    androidx.compose.ui.text.buildAnnotatedString {
                        append("$streams")
                        if (reported) {
                            withStyle(androidx.compose.ui.text.SpanStyle(color = p.muted)) { append(" / ") }
                            withStyle(androidx.compose.ui.text.SpanStyle(color = MaterialTheme.colorScheme.error)) { append("$drops") }
                        }
                    },
                    color = p.ink, fontSize = 26.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    letterSpacing = (-0.5).sp, maxLines = 1, softWrap = false,
                )
                Text(if (!reported) "обрывы — после обновления сервера" else if (sinceReset) "сейчас / после сброса" else "сейчас / за сутки",
                    color = p.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
        }
        com.wdtt.client.ui.minimal.MCard(Modifier.fillMaxWidth()) {
            com.wdtt.client.ui.minimal.MLabel("Трафик всех ключей")
            Row(verticalAlignment = Alignment.Bottom) {
                com.wdtt.client.ui.minimal.MBig(bytes(traffic), size = 30.sp)
            }
            // Все ключи по убыванию трафика; длинный список прокручивается внутри карточки.
            val sorted = keys.sortedByDescending { it.downBytes + it.upBytes }
            val max = (sorted.firstOrNull()?.let { it.downBytes + it.upBytes } ?: 1L).coerceAtLeast(1L)
            Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                sorted.forEach { k ->
                    com.wdtt.client.ui.minimal.MMeter(
                        k.label.ifBlank { "Без названия" },
                        bytes(k.downBytes + k.upBytes),
                        (k.downBytes + k.upBytes).toFloat() / max,
                    )
                }
            }
        }
    }
    val version = latest
    when (sheet) {
        "apps" -> TileDialog(
            "Обновились: $updated из ${apps.size}",
            named.filter { it.third.app.isNotBlank() }.sortedBy { it.third.app == version }
                .map { (_, name, d) -> name to if (d.app == version) "обновлено, $version" else "старая версия ${d.app}" },
            onDismiss = { sheet = null },
        )
        "online" -> {
            val now = named.filter { it.third.online }
            TileDialog(
                "Сейчас в сети: ${now.size}",
                now.map { (_, name, d) -> name to "потоков ${d.streams}" },
                onDismiss = { sheet = null },
            )
        }
        "drops" -> {
            val shown = named.filter { it.third.streams > 0 || (deviceDrops[it.first] ?: 0) > 0 }
                .sortedByDescending { deviceDrops[it.first] ?: 0 }
            TileDialog(
            if (sinceReset) "Потоки и обрывы после сброса" else "Потоки и обрывы за сутки",
            shown.map { (id, name, d) -> name to "потоков ${d.streams} · обрывов ${deviceDrops[id] ?: 0}" },
            details = { i ->
                val (id, _, d) = shown[i]
                dropDetails(d.report, digests?.get(ReportDigest.key(labels[id].orEmpty(), d.model)), digests != null, digestsFailed)
            },
            onDismiss = { sheet = null },
            onReset = {
                com.wdtt.client.servers.DropCounter.reset(context, serverId, named.associate { it.first to KeyDrops.of(it.third.report) })
                resetTick++
            },
            )
        }
    }
}
