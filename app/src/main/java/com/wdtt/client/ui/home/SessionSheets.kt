package com.wdtt.client.ui.home

import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.NetTypeProbe
import com.wdtt.client.lite.LinkHistory
import com.wdtt.client.lite.SessionTracker
import com.wdtt.client.lite.Uptime
import com.wdtt.client.lite.UptimeMark
import com.wdtt.client.ui.components.surface.ArdttBottomSheet
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Какую карточку сеанса открыть (2.2.21). */
internal enum class SessionCard { Time, Ping }

@Composable
internal fun SessionCardSheet(card: SessionCard, onDismiss: () -> Unit) {
    val s by SessionTracker.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp)) {
        when (card) {
            SessionCard.Time -> {
                val marks by com.wdtt.client.lite.UptimeLog.marks.collectAsState()
                TimeCard(s, marks, now)
            }
            SessionCard.Ping -> PingCard(s, now)
        }
    }
}

private fun clock(ms: Long) = SimpleDateFormat("HH:mm:ss", Locale("ru")).format(Date(ms))

/** «1:02:07». */
private fun sessionClock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
}

/** «1 ч 05 мин», «4 мин 10 с», «12 с». */
internal fun durationText(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s >= 3600 -> "%d ч %02d мин".format(s / 3600, (s % 3600) / 60)
        s >= 60 -> "%d мин %d с".format(s / 60, s % 60)
        else -> "$s с"
    }
}

@Composable
private fun Row2(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
    }
}

@Composable
internal fun TimeCard(s: SessionTracker.State, marks: List<UptimeMark>, now: Long) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var net by remember { mutableStateOf(NetTypeProbe.current(context)) }
    LaunchedEffect(now / 5000) { net = NetTypeProbe.current(context) }
    Text("Время подключения", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
    val (_, days) = rememberUptimeDays(marks, now)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatBox("Текущий сеанс", if (s.active) sessionClock(now - s.startMs) else "—")
        StatBox("За 30 дней", hoursText(days.sumOf { it.ms(Uptime.Works, Uptime.Lists) }))
    }
    UptimeHistory(marks, now)
    if (!s.active) {
        Text("Подключение не активно.", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        return
    }
    val breaks = s.breaksMs(now)
    Row2("Начало сеанса", clock(s.startMs))
    Row2("Без связи", if (s.breaks.isEmpty()) "не было" else "${durationText(breaks)} · перерывов: ${s.breaks.size}")
    Row2(
        "Сеть",
        when (net) {
            NetTypeProbe.CELL -> "мобильная"
            NetTypeProbe.WIFI -> "Wi‑Fi"
            "" -> "нет"
            else -> "другая"
        },
    )
    if (s.breaks.isNotEmpty()) {
        Text("Перерывы", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        s.breaks.takeLast(8).reversed().forEach { b ->
            Column(
                Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(10.dp))
                    .background(scheme.surfaceVariant).padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    clock(b.startMs) + " · " + (if (b.endMs == 0L) "идёт ${durationText(b.durationMs(now))}" else durationText(b.durationMs(now))),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(b.reason.replaceFirstChar { it.uppercase() }, fontSize = 12.sp, color = scheme.onSurfaceVariant)
            }
        }
        if (s.breaks.size > 8) Text("Показаны последние 8.", fontSize = 12.sp, color = scheme.onSurfaceVariant)
    }
}

@Composable
private fun PingCard(s: SessionTracker.State, now: Long) {
    val scheme = MaterialTheme.colorScheme
    Text("Задержка", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
    if (!s.active || s.pingCount == 0L) {
        Text("Подключение не активно.", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
    } else {
        val current = s.pings.lastOrNull()?.takeIf { now - it.atMs < 15_000 }?.ms
        Row2("Сейчас", current?.let { "$it мс" } ?: "—")
        Row2("Средняя за сеанс", "${s.pingAvg} мс")
        Row2("Наименьшая", "${s.pingMin} мс")
        Row2("Наибольшая", "${s.pingMax} мс")
    }
    val samples by LinkHistory.samples.collectAsState()
    var window by remember { mutableLongStateOf(DEFAULT_CHART_WINDOW_MS) }
    val top = samples.filter { now - it.atMs <= window }.maxOfOrNull { it.pingMs ?: 0L } ?: 0L
    ChartRange(window) { window = it }
    ColorLegend(LinkQuality.entries.map { it.color to it.label.replaceFirstChar { c -> c.uppercase() } })
    HistoryChart(
        "Задержка", samples, now, window,
        listOf(ChartLine(scheme.primary, { s -> s.pingMs?.let(PingColors::of) }) { it.pingMs?.toFloat() }),
        0f..maxOf(100f, top * 1.1f), { listOfNotNull("${it.pingMs} мс", it.pingMs?.let(LinkQuality::ofPing)?.label).joinToString(" · ") },
    )
    HistoryChart(
        "Сигнал мобильной сети", samples, now, window,
        listOf(ChartLine(UpColor, { s -> s.dbm?.let { LinkQuality.ofSignal(it).color } }) { it.dbm?.toFloat() }),
        // От «почти нет» до «отлично» в сетях LTE.
        -125f..-65f, { s -> listOfNotNull("${s.dbm} дБм".replace('-', '\u2212'), s.dbm?.let { LinkQuality.ofSignal(it).label }).joinToString(" · ") },
    )
}
