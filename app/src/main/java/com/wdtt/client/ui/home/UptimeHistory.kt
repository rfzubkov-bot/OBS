package com.wdtt.client.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.lite.Uptime
import com.wdtt.client.lite.UptimeDay
import com.wdtt.client.lite.UptimeMark
import com.wdtt.client.lite.UptimeMarks
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val SHORT_DAYS = 7

private fun color(state: Uptime): Color = when (state) {
    Uptime.Works -> DownColor
    Uptime.Lists -> WhitelistOrange
    Uptime.Down -> PingColors.Bad
    Uptime.Paused -> UpColor
    Uptime.Off -> Color.Transparent
}

/** Лента подключения по дням: сегодня сверху. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UptimeHistory(marks: List<UptimeMark>, now: Long) {
    val scheme = MaterialTheme.colorScheme
    // Лента меняется раз в минуту, а не каждую секунду вместе со временем сеанса.
    val minute = now / 60_000
    val days = remember(marks, minute) { UptimeMarks.days(marks, now) }
    var all by remember { mutableStateOf(false) }
    Text("История за 30 дней", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
    if (days.isEmpty()) {
        Text("История появится после подключения.", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(Uptime.Works to "Работает", Uptime.Lists to "Белые списки", Uptime.Down to "Нет связи", Uptime.Paused to "Пауза").forEach { (state, name) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(8.dp).background(color(state), CircleShape))
                Text(name, fontSize = 12.sp, color = scheme.onSurfaceVariant)
            }
        }
    }
    days.take(if (all) UptimeMarks.DAYS else SHORT_DAYS).forEachIndexed { i, day -> DayRow(day, today = i == 0) }
    if (!all && days.size > SHORT_DAYS) {
        ArdttButton(text = "Показать все дни", variant = ArdttButtonVariant.Tonal, onClick = { all = true }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun DayRow(day: UptimeDay, today: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val works = day.ms(Uptime.Works, Uptime.Lists)
    val lists = day.ms(Uptime.Lists)
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(
                if (today) "Сегодня" else SimpleDateFormat("d MMMM", Locale("ru")).format(Date(day.start)),
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
            )
            Text(
                if (works > 0) durationText(works) else "не подключалось",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            )
        }
        Canvas(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(4.dp)).background(scheme.surfaceVariant)) {
            val whole = (day.end - day.start).toFloat()
            day.spans.forEach { s ->
                // Короткий обрыв тоже виден: не тоньше 1,5 dp.
                val w = ((s.to - s.from) / whole * size.width).coerceAtLeast(1.5.dp.toPx())
                drawRect(color(s.state), Offset((s.from - day.start) / whole * size.width, 0f), Size(w, size.height))
            }
        }
        val notes = listOfNotNull(
            if (day.drops > 0) "обрывов: ${day.drops}" else null,
            if (lists > 0) "белые списки: ${durationText(lists)}" else null,
        )
        if (notes.isNotEmpty()) Text(notes.joinToString(" · ").replaceFirstChar { it.uppercase() }, fontSize = 12.sp, color = scheme.onSurfaceVariant)
    }
}
