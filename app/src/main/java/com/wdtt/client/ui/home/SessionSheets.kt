package com.wdtt.client.ui.home

import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.NetTypeProbe
import com.wdtt.client.lite.SessionTracker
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
            SessionCard.Time -> TimeCard(s, now)
            SessionCard.Ping -> PingCard(s, now)
        }
    }
}

private fun clock(ms: Long) = SimpleDateFormat("HH:mm:ss", Locale("ru")).format(Date(ms))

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
private fun TimeCard(s: SessionTracker.State, now: Long) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var net by remember { mutableStateOf(NetTypeProbe.current(context)) }
    LaunchedEffect(now / 5000) { net = NetTypeProbe.current(context) }
    Text("Время подключения", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
    if (!s.active) {
        Text("Подключение не активно.", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        return
    }
    val total = now - s.startMs
    val breaks = s.breaksMs(now)
    Row2("Начало сеанса", clock(s.startMs))
    Row2("Длительность", durationText(total))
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
        Text("Данные появятся после подключения.", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        return
    }
    val current = s.pings.lastOrNull()?.takeIf { now - it.atMs < 15_000 }?.ms
    Row2("Сейчас", current?.let { "$it мс" } ?: "—")
    Row2("Средняя за сеанс", "${s.pingAvg} мс")
    Row2("Наименьшая", "${s.pingMin} мс")
    Row2("Наибольшая", "${s.pingMax} мс")
    Text("За 5 минут", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
    PingChart(s.pings, now)
}

/** Линия пинга за последние 5 минут; цвет — как у плитки «Пинг». */
@Composable
private fun PingChart(points: List<SessionTracker.PingSample>, now: Long) {
    val scheme = MaterialTheme.colorScheme
    val grid = scheme.outline.copy(alpha = 0.25f)
    val line = PingColors.of(points.lastOrNull()?.ms ?: 0L) ?: scheme.primary
    val window = SessionTracker.PING_WINDOW_MS
    val maxMs = (points.maxOfOrNull { it.ms } ?: 0L).coerceAtLeast(100L)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Canvas(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(12.dp)).background(scheme.surfaceVariant).padding(8.dp)) {
            for (i in 1..3) {
                val y = size.height * i / 4f
                drawLine(grid, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            }
            val visible = points.filter { now - it.atMs <= window }
            if (visible.size < 2) return@Canvas
            val path = Path()
            visible.forEachIndexed { i, p ->
                val x = size.width * (1f - (now - p.atMs).toFloat() / window)
                val y = size.height * (1f - p.ms.toFloat() / maxMs)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, line, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
        }
        Row(Modifier.fillMaxWidth()) {
            Text("5 мин назад", fontSize = 11.sp, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text("до $maxMs мс · сейчас", fontSize = 11.sp, color = scheme.onSurfaceVariant)
        }
    }
}
