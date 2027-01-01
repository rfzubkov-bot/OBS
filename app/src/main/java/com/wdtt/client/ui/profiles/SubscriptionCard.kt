package com.wdtt.client.ui.profiles

import com.wdtt.client.ui.rememberFold
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.ProfileSubscription
import com.wdtt.client.ui.components.control.ArdttTextField
import com.wdtt.client.ui.components.control.LiteSwitch
import com.wdtt.client.ui.components.surface.ArdttDialog
import com.wdtt.client.ui.components.surface.ArdttDialogAction
import com.wdtt.client.ui.minimal.MCard
import com.wdtt.client.ui.minimal.MChip
import java.util.Locale

/** Сколько ключей видно у свёрнутой подписки. */
private const val COLLAPSED_KEYS = 3

internal fun keysWord(n: Int): String = when {
    n % 10 == 1 && n % 100 != 11 -> "ключ"
    n % 10 in 2..4 && n % 100 !in 12..14 -> "ключа"
    else -> "ключей"
}

/** «24 ключа · обновлена 2 ч назад · авто 12 ч». */
internal fun subscriptionLine(sub: ProfileSubscription, keys: Int, now: Long): String {
    val ago = now - sub.lastSyncAt
    val updated = when {
        sub.lastSyncAt <= 0L -> "не обновлялась"
        ago < 60_000L -> "обновлена только что"
        ago < 3_600_000L -> "обновлена ${ago / 60_000L} мин назад"
        ago < 48 * 3_600_000L -> "обновлена ${ago / 3_600_000L} ч назад"
        else -> "обновлена ${ago / 86_400_000L} дн назад"
    }
    val auto = if (sub.autoHours > 0) "авто ${sub.autoHours} ч" else "вручную"
    return "$keys ${keysWord(keys)} · $updated · $auto"
}

/**
 * 4.0.0: после замера пинга ключи идут от лучшего к худшему, не ответившие — в конце.
 * В свёрнутой карточке выбранный ключ виден всегда: не вошёл в первые — занимает последнее место.
 */
internal fun subscriptionKeys(
    keys: List<ConnectionProfile>,
    pings: Map<String, Long>,
    activeId: String,
    expanded: Boolean,
): List<ConnectionProfile> {
    // Пока идёт замер (0), строки не прыгают.
    val measured = keys.any { it.id in pings } && keys.none { pings[it.id] == 0L }
    val sorted = if (measured) keys.sortedBy { k -> pings[k.id]?.takeIf { it > 0 } ?: Long.MAX_VALUE } else keys
    if (expanded || sorted.size <= COLLAPSED_KEYS) return sorted
    val top = sorted.take(COLLAPSED_KEYS)
    val active = sorted.firstOrNull { it.id == activeId }
    return if (active == null || active in top) top else top.dropLast(1) + active
}

/** «12,0 из 100 ГБ»; пусто, если сервер лимит не сообщил. */
internal fun subscriptionTraffic(sub: ProfileSubscription): String {
    if (sub.trafficLimitMb <= 0.0) return ""
    fun gb(mb: Double) = String.format(Locale("ru"), "%.1f", mb / 1024.0).removeSuffix(",0")
    return "${gb(sub.remoteTrafficUsedMb)} из ${gb(sub.trafficLimitMb)} ГБ"
}

internal class SubscriptionActions(
    val refresh: () -> Unit,
    val settings: () -> Unit,
    val ping: () -> Unit,
    val rename: () -> Unit,
    val copyLink: () -> Unit,
    val delete: () -> Unit,
)

@Composable
internal fun SubscriptionCard(
    sub: ProfileSubscription,
    keys: List<ConnectionProfile>,
    activeId: String,
    pings: Map<String, Long>,
    busy: Boolean,
    actions: SubscriptionActions,
    onKey: (String) -> Unit,
) {
    var expanded by rememberFold(sub.id)
    var menu by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val muted = scheme.onSurfaceVariant
    MCard(Modifier.fillMaxWidth(), selected = keys.any { it.id == activeId }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                sub.name,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Действия с подпиской") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    fun item(text: String, action: () -> Unit) = @Composable {
                        DropdownMenuItem(text = { Text(text) }, onClick = { menu = false; action() })
                    }
                    item("Обновить сейчас", actions.refresh)()
                    item("Настройки обновления", actions.settings)()
                    item("Проверить пинг всех", actions.ping)()
                    item("Переименовать", actions.rename)()
                    item("Скопировать ссылку", actions.copyLink)()
                    item("Удалить подписку", actions.delete)()
                }
            }
        }
        Text(
            if (busy) "обновляется…" else subscriptionLine(sub, keys.size, System.currentTimeMillis()),
            style = MaterialTheme.typography.bodySmall, color = muted,
        )
        subscriptionTraffic(sub).takeIf { it.isNotEmpty() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = muted)
        }
        if (sub.lastSyncError.isNotBlank()) {
            Text("Не обновилась: ${sub.lastSyncError}", style = MaterialTheme.typography.bodySmall, color = scheme.error)
        }
        // Выбранный ключ виден и у свёрнутой подписки.
        val shown = subscriptionKeys(keys, pings, activeId, expanded)
        shown.forEach { p ->
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Открыть сведения о ключе") { onKey(p.id) }.padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(8.dp).background(if (p.id == activeId) scheme.primary else scheme.outline.copy(alpha = 0.3f), CircleShape))
                Text(
                    com.wdtt.client.lite.CountryFlag.withFlag(p.name.ifBlank { "Ключ" }),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (p.id == activeId) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val ms = pings[p.id]
                if (ms != null) Text(
                    when {
                        ms == 0L -> "…"
                        ms < 0L -> "нет ответа"
                        else -> "$ms мс"
                    },
                    style = MaterialTheme.typography.labelMedium, color = muted,
                )
            }
        }
        if (keys.size > COLLAPSED_KEYS) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val rest = keys.size - COLLAPSED_KEYS
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = muted)
                Text(if (expanded) "Свернуть" else "Ещё $rest ${keysWord(rest)}", style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun SubscriptionSettingsDialog(
    sub: ProfileSubscription,
    onDismiss: () -> Unit,
    onSave: (autoHours: Int, pingSwitch: Boolean) -> Unit,
) {
    var auto by remember(sub.id) { mutableStateOf(sub.autoHours > 0) }
    var hours by remember(sub.id) { mutableStateOf(sub.autoHours.takeIf { it > 0 } ?: ProfileSubscription.DEFAULT_AUTO_HOURS) }
    var pingSwitch by remember(sub.id) { mutableStateOf(sub.pingSwitch) }
    ArdttDialog(
        title = sub.name,
        onDismissRequest = onDismiss,
        confirmAction = ArdttDialogAction("Сохранить", onClick = { onSave(if (auto) hours else 0, pingSwitch) }),
        dismissAction = ArdttDialogAction("Отмена", onClick = onDismiss),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SwitchLine("Автообновление", if (auto) "Раз в $hours ч" else "Только вручную", auto) { auto = it }
            if (auto) androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProfileSubscription.AUTO_HOURS.forEach { h -> MChip("$h ч", selected = hours == h, onClick = { hours = h }) }
            }
            SwitchLine(
                "Переключать по пингу",
                "Если ключ не отвечает, ОБС берёт самый быстрый рабочий из этой подписки.",
                pingSwitch,
            ) { pingSwitch = it }
        }
    }
}

@Composable
private fun SwitchLine(title: String, note: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LiteSwitch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
internal fun SubscriptionRenameDialog(sub: ProfileSubscription, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember(sub.id) { mutableStateOf(sub.name) }
    ArdttDialog(
        title = "Название подписки",
        onDismissRequest = onDismiss,
        confirmAction = ArdttDialogAction("Сохранить", enabled = name.isNotBlank(), onClick = { onSave(name) }),
        dismissAction = ArdttDialogAction("Отмена", onClick = onDismiss),
    ) {
        ArdttTextField(value = name, onValueChange = { name = it }, label = "Название")
    }
}
