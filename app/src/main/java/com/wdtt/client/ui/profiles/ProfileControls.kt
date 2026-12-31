package com.wdtt.client.ui.profiles

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material.icons.outlined.Public
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelManager
import com.wdtt.client.lite.AutoPower
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.PowerLevel
import com.wdtt.client.ui.home.LogsSheet
import com.wdtt.client.ui.home.MiniSwitchRow
import com.wdtt.client.ui.home.SiteCheckSheet
import com.wdtt.client.ui.home.TrafficStatsUi
import kotlinx.coroutines.launch

/**
 * 2.2.71: режимы подключения во вкладке «Профили»: мощность, канал входа, RAW, пауза при
 * слабой сети и кнопки журнала, проверки сайтов и статистики. Всё применяется сразу,
 * без выключения VPN (как раньше на главной и в настройках).
 */
@Composable
internal fun ProfileControls(settingsStore: SettingsStore, profile: ConnectionProfile?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lite = remember { LiteSettings(context) }
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val level by lite.powerLevel.collectAsStateWithLifecycle(PowerLevel.Default)
    val powerAuto by lite.powerAuto.collectAsStateWithLifecycle(false)
    val authMode by settingsStore.vkAuthMode.collectAsStateWithLifecycle(SettingsStore.VK_AUTH_TEAMS)
    val transport by settingsStore.turnTransport.collectAsStateWithLifecycle(SettingsStore.TURN_TRANSPORT_MIXED)
    val obfs by settingsStore.obfsMode.collectAsStateWithLifecycle("unified")
    val dns by settingsStore.vpnDns.collectAsStateWithLifecycle("server")
    val obsRaw by lite.obsRaw.collectAsStateWithLifecycle(true)
    val weakPause by lite.pauseOnWeak.collectAsStateWithLifecycle(true)
    val turnSplit by lite.turnSplit.collectAsStateWithLifecycle(false)
    val lanProxy by lite.lanProxy.collectAsStateWithLifecycle(false)
    val restartHours by lite.restartHours.collectAsStateWithLifecycle(0)
    var logsOpen by remember { mutableStateOf(false) }
    var sitesOpen by remember { mutableStateOf(false) }
    val phoneStateAsk = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { }
    fun applyLevel(new: PowerLevel) {
        scope.launch {
            lite.savePowerAuto(false)
            lite.savePowerLevel(new)
            // Connected: the streams restart with the new power, the VPN stays up.
            if (running) {
                settingsStore.saveWorkersPerHash(new.workers)
                TunnelManager.changeWorkers(new.workers, force = true)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Свёрнуто по умолчанию, как карточка подписки: в шапке — что сейчас выбрано.
        var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        com.wdtt.client.ui.minimal.MCard(Modifier.fillMaxWidth()) {
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxWidth()
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) { open = !open },
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Настройки подключения", style = MaterialTheme.typography.titleSmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
                    Text(
                        "мощность, канал входа, транспорт, маскировка, DNS, RAW, пауза",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                androidx.compose.material3.Icon(
                    if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (open) "Свернуть настройки" else "Развернуть настройки",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.animation.AnimatedVisibility(open) {
            Column {
            com.wdtt.client.ui.minimal.MLabel("Мощность", modifier = Modifier.padding(top = 12.dp))
            com.wdtt.client.ui.minimal.MSegment(
                options = listOf(
                    PowerLevel.Stable.name to "Эконом",
                    PowerLevel.Balanced.name to "Баланс",
                    PowerLevel.Maximum.name to "Максимум",
                    "auto" to "Авто",
                ),
                selected = if (powerAuto) "auto" else level.name,
                onSelect = { key ->
                    haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                    if (key == "auto") {
                        scope.launch {
                            lite.savePowerAuto(true)
                            AutoPower.apply(context, reconnect = false)
                            if (running) TunnelManager.changeWorkers(AutoPower.workers(lite), force = true)
                        }
                    } else {
                        applyLevel(PowerLevel.valueOf(key))
                    }
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            val direct = profile?.isProxy == true
            com.wdtt.client.ui.minimal.MLabel(
                if (direct) "Канал входа · этому профилю не нужен" else "Канал входа",
                modifier = Modifier.padding(top = 12.dp),
            )
            com.wdtt.client.ui.minimal.MSegment(
                options = listOf(
                    SettingsStore.VK_AUTH_DIRECT to "Прямой",
                    SettingsStore.VK_AUTH_TEAMS to "Teams",
                    SettingsStore.VK_AUTH_ACCOUNT to "VK",
                    SettingsStore.VK_AUTH_MAX to "MAX",
                ),
                selected = when {
                    authMode.equals(SettingsStore.VK_AUTH_DIRECT, true) -> SettingsStore.VK_AUTH_DIRECT
                    authMode.equals(SettingsStore.VK_AUTH_MAX, true) -> SettingsStore.VK_AUTH_MAX
                    authMode.equals(SettingsStore.VK_AUTH_ACCOUNT, true) -> SettingsStore.VK_AUTH_ACCOUNT
                    else -> SettingsStore.VK_AUTH_TEAMS
                },
                enabled = !direct,
                onSelect = { mode ->
                    val ready = when (mode) {
                        SettingsStore.VK_AUTH_ACCOUNT -> com.wdtt.client.vkauth.VkSession.hasSessionCookie()
                        SettingsStore.VK_AUTH_MAX -> com.wdtt.client.max.PersonalMax(context).bound()
                        else -> true
                    }
                    if (!ready) {
                        Toast.makeText(
                            context,
                            if (mode == SettingsStore.VK_AUTH_MAX) "Сначала войдите в MAX: Настройки → Канал входа." else "Сначала войдите в VK: Настройки → Канал входа.",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                        scope.launch {
                            settingsStore.saveVkAuthMode(mode)
                            com.wdtt.client.TunnelControl.applyNow(context, "Канал входа: ${com.wdtt.client.lite.ChannelFallback.name(mode)}")
                        }
                    }
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            // Транспорт, маскировка и DNS — как в «Настройки → Соединение», применяются сразу.
            com.wdtt.client.ui.minimal.MLabel(
                if (direct) "Транспорт · этому профилю не нужен" else "Транспорт",
                modifier = Modifier.padding(top = 12.dp),
            )
            com.wdtt.client.ui.minimal.MSegment(
                options = listOf(
                    SettingsStore.TURN_TRANSPORT_TCP to "TCP",
                    SettingsStore.TURN_TRANSPORT_UDP to "UDP",
                    SettingsStore.TURN_TRANSPORT_MIXED to "TCP+UDP",
                ),
                selected = SettingsStore.normalizeTurnTransport(transport),
                enabled = !direct,
                onSelect = {
                    haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                    scope.launch { settingsStore.saveTurnTransport(it); com.wdtt.client.TunnelControl.applyNow(context, "Транспорт: $it") }
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            com.wdtt.client.ui.minimal.MLabel(
                if (direct) "Маскировка · этому профилю не нужна" else "Маскировка",
                modifier = Modifier.padding(top = 12.dp),
            )
            com.wdtt.client.ui.minimal.MSegment(
                options = listOf("unified" to "Голос+видео", "audio" to "Аудио", "video" to "Видео"),
                selected = SettingsStore.normalizeObfsMode(obfs),
                enabled = !direct,
                onSelect = {
                    haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                    scope.launch { settingsStore.saveObfsMode(it); com.wdtt.client.TunnelControl.applyNow(context, "Маскировка: $it") }
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            com.wdtt.client.ui.minimal.MLabel("DNS", modifier = Modifier.padding(top = 12.dp))
            val dnsOptions = listOf("server" to "Сервер") + SettingsStore.DNS_PRESETS.map { it.id to it.title } + listOf("custom" to "Свой")
            dnsOptions.chunked(4).forEach { row ->
                com.wdtt.client.ui.minimal.MSegment(
                    options = row,
                    selected = dns,
                    onSelect = { id ->
                        haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                        scope.launch {
                            settingsStore.saveVpnDns(id)
                            if (id != "custom") com.wdtt.client.TunnelControl.applyNow(context, "DNS: $id")
                        }
                        if (id == "custom") {
                            Toast.makeText(context, "Свои адреса DNS вводятся в Настройки → Соединение.", Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            MiniSwitchRow(
                "Режим RAW",
                if (obsRaw) "ключи ОБС без WireGuard — меньше нагрузка" else "ключи ОБС через WireGuard",
                obsRaw,
            ) { on ->
                scope.launch {
                    lite.saveObsRaw(on)
                    if (running) com.wdtt.client.TunnelControl.restart(context)
                }
            }
            MiniSwitchRow(
                "Пауза при слабой сети",
                if (weakPause) "на EDGE/2G VPN ждёт сеть получше" else "VPN работает и на EDGE/2G",
                weakPause,
            ) { on ->
                scope.launch { lite.savePauseOnWeak(on) }
                if (on && !com.wdtt.client.lite.WeakNetworkPermission.granted(context)) {
                    phoneStateAsk.launch(android.Manifest.permission.READ_PHONE_STATE)
                }
            }
            MiniSwitchRow(
                "Дробить запрос TURN",
                "эксперимент: только TCP, может помочь, когда оператор не пускает",
                turnSplit,
            ) { on ->
                scope.launch {
                    lite.saveTurnSplit(on)
                    if (running) com.wdtt.client.TunnelControl.restart(context)
                }
            }
            MiniSwitchRow(
                "Прокси для своей сети",
                if (lanProxy) "телефон раздаёт интернет через сервер; самому телефону VPN не включается"
                else "для телевизора и ноутбука, вместо VPN на телефоне",
                lanProxy,
            ) { on ->
                scope.launch {
                    lite.saveLanProxy(on)
                    if (running) com.wdtt.client.TunnelControl.restart(context)
                }
            }
            if (lanProxy) LanProxyCard(settingsStore)
            com.wdtt.client.ui.minimal.MLabel("Переподключать по таймеру", modifier = Modifier.padding(top = 12.dp))
            com.wdtt.client.ui.minimal.MSegment(
                options = listOf("0" to "Нет", "1" to "1 ч", "3" to "3 ч", "6" to "6 ч", "12" to "12 ч"),
                selected = restartHours.toString(),
                onSelect = {
                    haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                    scope.launch { lite.saveRestartHours(it.toInt()) }
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            }
            }
        }
    
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.wdtt.client.ui.minimal.MQuickButton(Icons.Outlined.Description, "Журнал", { logsOpen = true }, Modifier.weight(1f))
            com.wdtt.client.ui.minimal.MQuickButton(Icons.Outlined.Public, "Сайты", { sitesOpen = true }, Modifier.weight(1f))
            com.wdtt.client.ui.minimal.MQuickButton(Icons.Outlined.BarChart, "Статистика", { TrafficStatsUi.open.value = true }, Modifier.weight(1f))
        }
    }
    if (logsOpen) LogsSheet(onDismiss = { logsOpen = false })
    if (sitesOpen) SiteCheckSheet(onDismiss = { sitesOpen = false })
}

/** Адрес и пароль прокси для других устройств этой сети. */
@Composable
private fun LanProxyCard(settingsStore: SettingsStore) {
    val port by settingsStore.socksPort.collectAsStateWithLifecycle(SettingsStore.DEFAULT_SOCKS_PORT)
    val user by settingsStore.socksUsername.collectAsStateWithLifecycle("")
    val pass by settingsStore.socksPassword.collectAsStateWithLifecycle("")
    val addresses = remember {
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.name.startsWith("tun") }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is java.net.Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
    }
    androidx.compose.foundation.text.selection.SelectionContainer {
        Text(
            "Адрес: ${addresses.joinToString().ifEmpty { "нет локальной сети (Wi-Fi или точка доступа)" }}\n" +
                "Порт: $port (HTTP или SOCKS5)\n" +
                (if (pass.isEmpty()) "Логин и пароль появятся после подключения." else "Логин: $user\nПароль: $pass") +
                "\nВключайте только в своей сети: внутри неё прокси не шифрует трафик.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
