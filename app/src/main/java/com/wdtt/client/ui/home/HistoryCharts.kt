package com.wdtt.client.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.lite.LinkHistory
import com.wdtt.client.lite.LinkHistory.Sample
import com.wdtt.client.ui.components.control.ArdttChoice
import com.wdtt.client.ui.components.control.ArdttChoiceChipRow
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

internal const val DEFAULT_CHART_WINDOW_MS = 5 * 60_000L

/** Период графиков. */
@Composable
internal fun ChartRange(window: Long, onChange: (Long) -> Unit) {
    ArdttChoiceChipRow(
        choices = listOf(
            ArdttChoice(DEFAULT_CHART_WINDOW_MS, "5 мин"),
            ArdttChoice(30 * 60_000L, "30 мин"),
            ArdttChoice(60 * 60_000L, "1 ч"),
            ArdttChoice(LinkHistory.KEEP_MS, "3 ч"),
        ),
        selected = window,
        onSelect = onChange,
    )
}

internal class ChartLine(val color: Color, val value: (Sample) -> Float?)

/** Ближайший к нажатию замер, у которого есть значение. */
internal fun nearestSample(samples: List<Sample>, atMs: Long, has: (Sample) -> Boolean): Sample? =
    samples.filter(has).minByOrNull { abs(it.atMs - atMs) }

/** График за период; нажатие показывает точное значение и время. */
@Composable
internal fun HistoryChart(
    title: String,
    samples: List<Sample>,
    now: Long,
    window: Long,
    lines: List<ChartLine>,
    range: ClosedFloatingPointRange<Float>,
    valueText: (Sample) -> String,
    emptyText: String = "За этот период данных нет.",
) {
    val scheme = MaterialTheme.colorScheme
    val has = { s: Sample -> lines.any { it.value(s) != null } }
    val visible = samples.filter { now - it.atMs in 0..window && has(it) }
    var picked by remember(window) { mutableStateOf<Long?>(null) }
    val shown = visible.firstOrNull { it.atMs == picked }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        (shown ?: visible.lastOrNull())?.let {
            val time = if (shown == null) "" else SimpleDateFormat("HH:mm:ss", Locale("ru")).format(Date(it.atMs)) + " · "
            Text(time + valueText(it), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
        }
    }
    if (visible.isEmpty()) {
        Text(emptyText, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        return
    }
    val tapData by rememberUpdatedState(visible to now)
    val span = (range.endInclusive - range.start).coerceAtLeast(0.001f)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Canvas(
            Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(12.dp)).background(scheme.surfaceVariant)
                .semantics { contentDescription = "График: $title" }
                .pointerInput(window) {
                    detectTapGestures { tap ->
                        val (list, end) = tapData
                        val at = end - ((1f - tap.x / size.width) * window).toLong()
                        picked = nearestSample(list, at) { true }?.atMs?.takeIf { it != picked }
                    }
                }
                .padding(vertical = 8.dp),
        ) {
            for (i in 1..3) {
                val y = size.height * i / 4f
                drawLine(scheme.outline.copy(alpha = 0.25f), Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            }
            fun x(s: Sample) = size.width * (1f - (now - s.atMs).toFloat() / window)
            fun y(v: Float) = size.height * (1f - ((v - range.start) / span).coerceIn(0f, 1f))
            for (line in lines) {
                val path = Path()
                var last: Sample? = null
                for (s in visible) {
                    val v = line.value(s) ?: continue
                    if (last == null || s.atMs - last.atMs > LinkHistory.GAP_MS) path.moveTo(x(s), y(v)) else path.lineTo(x(s), y(v))
                    last = s
                }
                drawPath(path, line.color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
            }
            shown?.let { s ->
                drawLine(scheme.onSurfaceVariant, Offset(x(s), 0f), Offset(x(s), size.height), strokeWidth = 1.dp.toPx())
                for (line in lines) line.value(s)?.let { drawCircle(line.color, 4.dp.toPx(), Offset(x(s), y(it))) }
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Text(
                when (window) {
                    LinkHistory.KEEP_MS -> "3 ч назад"
                    60 * 60_000L -> "1 ч назад"
                    else -> "${window / 60_000} мин назад"
                },
                fontSize = 11.sp, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f),
            )
            Text("сейчас", fontSize = 11.sp, color = scheme.onSurfaceVariant)
        }
    }
}

internal val DownColor = Color(0xFF22C55E)
internal val UpColor = Color(0xFF3B82F6)

private fun mbit(v: Float) = (if (v >= 10) "%.0f" else "%.1f").format(v).replace('.', ',')

/** Скорость через VPN. */
@Composable
internal fun SpeedSection() {
    val samples by LinkHistory.samples.collectAsState()
    var window by remember { mutableLongStateOf(DEFAULT_CHART_WINDOW_MS) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    val top = samples.filter { now - it.atMs <= window }.maxOfOrNull { maxOf(it.downMbit, it.upMbit) } ?: 0f
    ChartRange(window) { window = it }
    HistoryChart(
        "Скорость", samples, now, window,
        listOf(ChartLine(DownColor) { it.downMbit }, ChartLine(UpColor) { it.upMbit }),
        0f..maxOf(1f, top * 1.1f),
        { "↓ ${mbit(it.downMbit)} · ↑ ${mbit(it.upMbit)} Мбит/с" },
    )
}
