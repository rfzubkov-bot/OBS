package com.wdtt.client.ui.profiles

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.PeerAddress
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.SubscriptionText
import com.wdtt.client.lite.SubscriptionTone
import com.wdtt.client.lite.TunnelActions
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.control.ArdttChoiceChip
import com.wdtt.client.ui.components.control.ArdttTextField
import com.wdtt.client.ui.components.surface.ArdttBottomSheet
import com.wdtt.client.ui.home.PingColors
import com.wdtt.client.ui.home.ToneColors
import kotlinx.coroutines.launch

/**
 * Profile details: subscription end, expiry warning setting, server facts.
 * A standard bottom sheet: closes by swiping down, tapping outside or the system back.
 */
@Composable
fun ProfileSheet(
    profile: ConnectionProfile,
    isActive: Boolean,
    ping: Long,
    onDismiss: () -> Unit,
    onOtherProfiles: (() -> Unit)? = null,
    onMakeActive: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lite = remember { LiteSettings(context) }
    val sub by remember(profile.id) { lite.subscription(profile.id) }.collectAsState(null)
    val warnDays by lite.warnDays.collectAsStateWithLifecycle(LiteSettings.DEFAULT_WARN_DAYS)
    val view = SubscriptionText.view(sub, warnDays)

    LaunchedEffect(profile.id) { TunnelActions.refreshSubscription(context, profile.id) }
    var transferOpen by remember { mutableStateOf(false) }
    if (transferOpen) {
        TransferSheet(profile = profile, onDismiss = { transferOpen = false }, onFinished = onDismiss)
        return
    }

    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp), maxHeightFraction = 0.82f) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                com.wdtt.client.lite.CountryFlag.withFlag(profile.name.ifBlank { "Профиль" }),
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.weight(1f, fill = false),
            )
            if (isActive) {
                Text(
                    "Активный",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        if (profile.isWarp) Block("Подключение") {
            Text("Cloudflare WARP", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
            Text(
                WARP_ABOUT,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (profile.isProxy) {
            val info = remember(profile.password) { com.wdtt.client.lite.ProxyLinks.info(profile.password) }
            Block("Ключ") {
                Text(
                    "${info?.title ?: "Прокси"} · ${profile.peer}",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                )
                Text(
                    "Подключение через Xray, без звонка VK. Пинг на главном экране — реальная задержка через ключ.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Bridge VLESS↔WDTT: the key reaches its server through a WDTT profile
            // (VK TURN → own server), for networks where only VK gets through.
            val store = remember { com.wdtt.client.ProfilesStore(context) }
            val all by store.profiles.collectAsStateWithLifecycle(emptyList())
            val carriers = all.filter { !it.isProxy }
            val via by remember(profile.id) { store.bridgeVia(profile.id) }.collectAsStateWithLifecycle("")
            if (carriers.isNotEmpty()) Block("Мост через WDTT") {
                Text(
                    "Ключ подключается к своему серверу не напрямую, а через туннель WDTT (звонок VK → ваш сервер). " +
                        "Помогает, когда сеть пропускает только VK. Выходной IP — сервера ключа.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val options = listOf("" to "Без моста") + carriers.map { it.id to it.name.ifBlank { it.peer } }
                options.forEach { (id, title) ->
                    val selected = via == id || (id.isEmpty() && carriers.none { it.id == via })
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { scope.launch { store.saveBridgeVia(profile.id, id) } }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Text(
                            title,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                }
                if (isActive && com.wdtt.client.TunnelManager.running.collectAsStateWithLifecycle().value) {
                    Text("Изменение применится при следующем подключении.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (!profile.isProxy) Block("Подписка") {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    view.short.replaceFirstChar { it.uppercase() },
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                )
                if (view.untilText.isNotEmpty()) {
                    Text(view.untilText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            view.barFraction?.let { SubscriptionBar(it, view.tone) }
            Text(view.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (!profile.isProxy) Block("Звонок VK") {
            var link by remember(profile.id, profile.vkHashes) { mutableStateOf(profile.vkHashes) }
            val saved = profile.vkHashes.isNotBlank()
            Text(
                if (saved) "Ссылка указана." else "Для подключения нужна ссылка на звонок VK.",
                style = MaterialTheme.typography.bodySmall,
                color = if (saved) MaterialTheme.colorScheme.onSurfaceVariant else ToneColors.Critical,
            )
            ArdttTextField(
                value = link,
                onValueChange = { link = it },
                placeholder = "https://vk.com/call/join/…",
                modifier = Modifier.fillMaxWidth(),
            )
            if (link.trim() != profile.vkHashes.trim()) {
                ArdttButton(
                    text = "Сохранить",
                    onClick = { scope.launch { TunnelActions.saveCallLink(context, profile.id, link) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // A new call made through the signed-in VK account.
            var vkSignedIn by rememberVkSignedIn()
            var creating by remember { mutableStateOf(false) }
            var vkNote by remember { mutableStateOf<String?>(null) }
            val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
            ArdttButton(
                text = if (saved) VkAccountText.CREATE_NEW_LINK else VkAccountText.CREATE_LINK,
                variant = ArdttButtonVariant.Outlined,
                busy = creating,
                enabled = !creating,
                onClick = {
                    scope.launch {
                        creating = true
                        vkNote = VkAccountText.CREATING
                        if (!vkSignedIn) {
                            val activity = context as? android.app.Activity
                            val login = com.wdtt.client.vkauth.VkLoginActivity.login(activity ?: context)
                            vkSignedIn = com.wdtt.client.vkauth.VkSession.hasSessionCookie()
                            if (login.isFailure || !vkSignedIn) {
                                creating = false
                                vkNote = VkAccountText.LOGIN_CANCELLED
                                haptics.perform(com.wdtt.client.ui.motion.Haptic.Reject)
                                return@launch
                            }
                        }
                        val r = TunnelActions.createCallLink(context, profile.id)
                        creating = false
                        r.onSuccess {
                            vkNote = VkAccountText.CREATED
                            haptics.perform(com.wdtt.client.ui.motion.Haptic.Confirm)
                        }.onFailure {
                            vkNote = it.message ?: "Не удалось создать ссылку."
                            haptics.perform(com.wdtt.client.ui.motion.Haptic.Reject)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            vkNote?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Block("Сервер") {
            InfoRow("Адрес", PeerAddress.host(profile.peer))
            InfoRow("Пинг", if (ping > 0) "$ping мс" else "нет подключения", PingColors.of(ping))
            InfoRow("Устройства", sub?.let { "${it.boundDevices} из ${it.maxDevices}" } ?: "нет данных")
        }

        ArdttButton(
            text = "Перенести на другое устройство",
            variant = ArdttButtonVariant.Outlined,
            onClick = { transferOpen = true },
            modifier = Modifier.fillMaxWidth(),
        )

        if (onMakeActive != null && !isActive) {
            ArdttButton(text = "Сделать активным", onClick = onMakeActive, modifier = Modifier.fillMaxWidth())
        }
        if (onDelete != null) {
            ArdttButton(
                text = "Удалить профиль",
                onClick = onDelete,
                variant = ArdttButtonVariant.Danger,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (onOtherProfiles != null) {
            ArdttButton(
                text = "Другие профили",
                onClick = onOtherProfiles,
                variant = ArdttButtonVariant.Tonal,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Block(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (title != null) {
            Text(
                title.uppercase(),
                style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.outline,
            )
        }
        content()
    }
}

@Composable
private fun SubscriptionBar(fraction: Float, tone: SubscriptionTone) {
    val target = when (tone) {
        SubscriptionTone.Warn -> ToneColors.Warn
        SubscriptionTone.Critical, SubscriptionTone.Expired -> ToneColors.Critical
        else -> Color(0xFF22C55E)
    }
    val color by animateColorAsState(target, tween(300), label = "bar")
    // Grows from zero when the sheet opens, then follows changes.
    val width = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(fraction) {
        width.animateTo(fraction, tween(700, delayMillis = 150, easing = androidx.compose.animation.core.FastOutSlowInEasing))
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
    ) {
        Box(Modifier.fillMaxWidth(width.value).height(8.dp).clip(RoundedCornerShape(8.dp)).background(color))
    }
}

@Composable
private fun InfoRow(label: String, value: String, dot: Color? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        if (dot != null) Box(Modifier.padding(end = 6.dp).size(7.dp).background(dot, CircleShape))
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
    }
}
