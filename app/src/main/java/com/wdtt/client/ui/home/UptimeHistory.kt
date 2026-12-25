package com.wdtt.client.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.lite.Uptime
import com.wdtt.client.lite.UptimeDay
import com.wdtt.client.lite.UptimeMark
import com.wdtt.client.lite.UptimeMarks
import com.wdtt.client.lite.UptimeSpan
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private fun color(state: Uptime): Color = when (state) {
    Uptime.Works -> DownColor
    Uptime.Lists -> WhitelistOrange
    Uptime.Down -> PingColors.Bad
    Uptime.Paused -> UpColor
    Uptime.Off -> Color.Transparent
}

private val names = listOf(Uptime.Works to "Работает", Uptime.Lists to "Белые списки", Uptime.Down to "Нет связи", Uptime.Paused to "Пауза")

private fun hm(ms: Long) = SimpleDateFormat("HH:mm", Locale("ru")).format(Date(ms))

/** «Белые списки: 13:20–13:45, 25 мин». */
internal fun spanText(s: UptimeSpan, now: Long): String {
    val name = names.firstOrNull { it.first == s.state }?.second ?: "VPN отключён"
    val until = if (s.to >= now) " – сейчас" else "–${hm(s.to)}"
    return "$name: ${hm(s.from)}$until, ${durationText(s.to - s.from).removeSuffix(" 0 с")}"
}

/** Цвета и их названия. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColorLegend(items: List<Pair<Color, String>>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items.forEach { (color, name) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(8.dp).background(color, CircleShape))
                Text(name, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** «333 ч», «45 мин». */
internal fun hoursText(ms: Long): String = if (ms >= 60 * 60_000L) "${ms / (60 * 60_000L)} ч" else "${ms / 60_000} мин"

/** Доля времени без обрывов среди включённого; был хоть один обрыв — не больше 99. */
internal fun steadyPercent(days: List<UptimeDay>): Int? {
    val works = days.sumOf { it.ms(Uptime.Works, Uptime.Lists) }
    val down = days.sumOf { it.ms(Uptime.Down) }
    if (works + down == 0L) return null
    return (works * 100 / (works + down)).toInt().coerceAtMost(if (down > 0) 99 else 100)
}

/** Дни от сегодняшнего назад; пересчитываются раз в минуту, а не каждую секунду. */
@Composable
internal fun rememberUptimeDays(marks: List<UptimeMark>, now: Long): Pair<Long, List<UptimeDay>> =
    remember(marks, now / 60_000) { now to UptimeMarks.days(marks, now) }

private fun dayName(start: Long) = SimpleDateFormat("d MMMM", Locale("ru")).format(Date(start))

/** Лента выбранного дня и столбики за 30 дней: нажатие на столбик выбирает день. */
@Composable
internal fun UptimeHistory(marks: List<UptimeMark>, now: Long) {
    val scheme = MaterialTheme.colorScheme
    val (at, days) = rememberUptimeDays(marks, now)
    if (days.isEmpty()) {
        Text("История появится после подключения.", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        return
    }
    // Начало выбранного дня; null — сегодня, в том числе после полуночи.
    var chosen by remember { mutableStateOf<Long?>(null) }
    // Выбранный нажатием на ленту момент.
    var picked by remember { mutableStateOf<Long?>(null) }
    val day = days.firstOrNull { it.start == chosen } ?: days.first()
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(scheme.surfaceVariant).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DayStrip(day, today = day === days.first(), now = at, picked = picked, onPick = { picked = it })
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("30 дней", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            steadyPercent(days)?.let { Text("без обрывов $it %", fontSize = 12.sp, color = scheme.onSurfaceVariant) }
        }
        MonthBars(days, day) { chosen = it.start; picked = null }
        Row(Modifier.fillMaxWidth()) {
            val first = remember(days.first().start) {
                Calendar.getInstance().apply { timeInMillis = days.first().start; add(Calendar.DAY_OF_YEAR, 1 - UptimeMarks.DAYS) }.timeInMillis
            }
            Text(dayName(first), fontSize = 11.sp, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text("сегодня", fontSize = 11.sp, color = scheme.onSurfaceVariant)
        }
        ColorLegend(names.map { (state, name) -> color(state) to name })
    }
    Text("Нажатие на столбик выбирает день, нажатие на ленту показывает время и состояние.", fontSize = 12.sp, color = scheme.onSurfaceVariant)
}

@Composable
private fun DayStrip(day: UptimeDay, today: Boolean, now: Long, picked: Long?, onPick: (Long?) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val works = day.ms(Uptime.Works, Uptime.Lists)
    val lists = day.ms(Uptime.Lists)
    val whole = day.end - day.start
    var slop by remember { mutableLongStateOf(0L) }
    val shown = picked?.takeIf { it >= day.start && it < day.end }?.let { day.spanAt(it, slop, now) }
    val tap by rememberUpdatedState { part: Float, finger: Float ->
        slop = (finger * whole).toLong()
        val at = (day.start + (part * whole).toLong()).coerceIn(day.start, day.end - 1)
        onPick(if (shown != null && day.spanAt(at, slop, now) == shown) null else at)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (today) "Сегодня" else SimpleDateFormat("EE, d MMMM", Locale("ru")).format(Date(day.start)).replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
        )
        Text(
            if (works > 0) durationText(works) else "не подключалось",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Canvas(
            Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(8.dp)).background(scheme.outline.copy(alpha = 0.25f))
                .semantics { contentDescription = "Лента: ${dayName(day.start)}" }
                .pointerInput(Unit) { detectTapGestures { tap(it.x / size.width, 6.dp.toPx() / size.width) } },
        ) {
            // Короткие поверх длинных: иначе соседний участок закрывал обрыв.
            day.spans.sortedByDescending { it.to - it.from }.forEach { s ->
                // Короткий обрыв тоже виден: не тоньше 2 dp.
                val w = ((s.to - s.from).toFloat() / whole * size.width).coerceAtLeast(2.dp.toPx())
                val fade = if (shown == null || s == shown) 1f else 0.3f
                drawRect(color(s.state).copy(alpha = color(s.state).alpha * fade), Offset((s.from - day.start).toFloat() / whole * size.width, 0f), Size(w, size.height))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("00", "06", "12", "18", "24").forEach { Text(it, fontSize = 11.sp, color = scheme.onSurfaceVariant) }
        }
    }
    shown?.let { s ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(8.dp).background(if (s.state == Uptime.Off) scheme.outline else color(s.state), CircleShape))
            Text(spanText(s, now), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
        }
    }
    val notes = listOfNotNull(
        if (day.drops > 0) "обрывов: ${day.drops}" else null,
        if (lists > 0) "белые списки: ${durationText(lists)}" else null,
    )
    if (notes.isNotEmpty()) Text(notes.joinToString(" · ").replaceFirstChar { it.uppercase() }, fontSize = 12.sp, color = scheme.onSurfaceVariant)
}

/** Столбик — день: высота по часам, цвета снизу вверх как на ленте. Сегодня справа. */
@Composable
private fun MonthBars(days: List<UptimeDay>, chosen: UptimeDay, onDay: (UptimeDay) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val tap by rememberUpdatedState { part: Float ->
        days.getOrNull(UptimeMarks.DAYS - 1 - (part * UptimeMarks.DAYS).toInt().coerceIn(0, UptimeMarks.DAYS - 1))?.let(onDay)
        Unit
    }
    Canvas(
        Modifier.fillMaxWidth().height(72.dp)
            .semantics { contentDescription = "Столбики за 30 дней" }
            .pointerInput(Unit) { detectTapGestures { tap(it.x / size.width) } },
    ) {
        val slot = size.width / UptimeMarks.DAYS
        val bar = slot * 0.72f
        val corner = CornerRadius(2.dp.toPx())
        for (i in 0 until UptimeMarks.DAYS) {
            val x = size.width - slot * (i + 1) + (slot - bar) / 2
            val day = days.getOrNull(i)
            val selected = day === chosen
            drawRoundRect(scheme.outline.copy(alpha = if (selected) 0.35f else 0.15f), Offset(x, 0f), Size(bar, size.height), corner)
            if (day == null) continue
            var y = size.height
            for ((state, _) in names) {
                val ms = day.ms(state)
                if (ms <= 0) continue
                // Короткий обрыв тоже виден.
                val h = minOf((ms.toFloat() / (day.end - day.start) * size.height).coerceAtLeast(2.dp.toPx()), y)
                y -= h
                drawRect(color(state).copy(alpha = if (selected) 1f else 0.55f), Offset(x, y), Size(bar, h))
            }
        }
    }
}
