package com.wdtt.client.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wdtt.client.WhitelistProbe
import com.wdtt.client.ui.components.surface.ArdttBottomSheet

/** Оранжевый белых списков — как в заголовке уведомления. */
internal val WhitelistOrange = Color(0xFFFF8A00)

/** «5 мин назад», «только что» — когда была проверка. */
internal fun whitelistAgo(checkedAtMs: Long, nowMs: Long): String {
    val s = ((nowMs - checkedAtMs) / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "только что"
        s < 3600 -> "${s / 60} мин назад"
        else -> "${s / 3600} ч назад"
    }
}

/** Карточка снизу с подробностями проверки белых списков (2.2.11, по образцу qWDTT 1.4.3). */
@Composable
fun WhitelistsSheet(details: WhitelistProbe.Details, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp)) {
        val whitelist = details.status == WhitelistProbe.Status.WHITELIST
        Text(
            if (whitelist) "Белые списки" else "Белых списков нет",
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = if (whitelist) WhitelistOrange else scheme.onSurface,
        )
        Column {
            if (details.operator.isNotBlank()) Line("Оператор", details.operator)
            Line("Сеть", details.network)
            Line("Проверено", whitelistAgo(details.checkedAtMs, System.currentTimeMillis()))
        }
        if (details.available.isNotEmpty()) Line("Открываются", details.available.joinToString(", "))
        if (details.unavailable.isNotEmpty()) Line("Не открываются", details.unavailable.joinToString(", "))
        Text(
            if (whitelist)
                "Оператор пропускает только разрешённые сайты. OBS работает через сервисы VK — они в белых списках, поэтому подключение продолжает работать."
            else
                "Интернет в этой сети открыт. OBS работает как обычно.",
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Line(label: String, value: String) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}
