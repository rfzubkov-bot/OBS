package com.wdtt.client.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.lite.LinkHistory
import com.wdtt.client.lite.LinkHistory.Sample
import com.wdtt.client.lite.SessionTracker
import com.wdtt.client.ui.components.control.ArdttChoice
import com.wdtt.client.ui.components.control.ArdttChoiceChipRow
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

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

/** [colorOf] красит каждый отрезок по его значению; без него линия одного цвета. */
internal class ChartLine(val color: Color, val colorOf: ((Sample) -> Color?)? = null, val value: (Sample) -> Float?) {
    fun colorAt(s: Sample): Color = colorOf?.invoke(s) ?: color
}

/** Ближайший к нажатию замер, у которого есть значение. */
internal fun nearestSample(samples: List<Sample>, atMs: Long, has: (Sample) -> Boolean): Sample? =
    samples.filter(has).minByOrNull { abs(it.atMs - atMs) }

/** Круглые деления шкалы внутри [range]: два–четыре, с шагом 1, 2 или 5. */
internal fun axisTicks(range: ClosedFloatingPointRange<Float>): List<Float> {
    val span = range.endInclusive - range.start
    if (span <= 0f) return emptyList()
    val rough = span / 3.0
    val base = 10.0.pow(floor(log10(rough)))
    val step = base * when {
        rough / base <= 1.0 -> 1
        rough / base <= 2.0 -> 2
        rough / base <= 5.0 -> 5
        else -> 10
    }
    return generateSequence(ceil(range.start / step) * step) { it + step }
        .takeWhile { it <= range.endInclusive }.map { it.toFloat() }.toList()
}

/** Плитка показателя: название, крупное значение, под ним — пояснение. */
@Composable
internal fun RowScope.StatBox(label: String, value: String, note: String = "", noteColor: Color? = null) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(scheme.surfaceVariant).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(label, fontSize = 12.sp, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            value, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.fillMaxWidth(),
        )
        if (note.isNotEmpty()) Text(
            note, fontSize = 12.sp, color = noteColor ?: scheme.onSurfaceVariant,
            maxLines = 1, textAlign = TextAlign.End, modifier = Modifier.fillMaxWidth(),
        )
    }
}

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
    /** Подпись справа, пока ничего не выбрано; null — последнее значение. */
    summary: String? = null,
    emptyText: String = "За этот период данных нет.",
) {
    val scheme = MaterialTheme.colorScheme
    val has = { s: Sample -> lines.any { it.value(s) != null } }
    val visible = samples.filter { now - it.atMs in 0..window && has(it) }
    var picked by remember(window) { mutableStateOf<Long?>(null) }
    val shown = visible.firstOrNull { it.atMs == picked }
    val measurer = rememberTextMeasurer()
    val axisStyle = TextStyle(fontSize = 10.sp, color = scheme.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        (shown ?: visible.lastOrNull())?.let {
            val time = if (shown == null) "" else SimpleDateFormat("HH:mm:ss", Locale("ru")).format(Date(it.atMs)) + " · "
            Text(if (shown == null && summary != null) summary else time + valueText(it), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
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
            Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(12.dp)).background(scheme.surfaceVariant)
                .semantics { contentDescription = "График: $title" }
                .pointerInput(window) {
                    detectTapGestures { tap ->
                        val (list, end) = tapData
                        val left = AXIS_WIDTH.toPx()
                        val part = (tap.x - left) / (size.width - left - CHART_END.toPx())
                        val at = end - ((1f - part) * window).toLong()
                        picked = nearestSample(list, at) { true }?.atMs?.takeIf { it != picked }
                    }
                }
                .padding(vertical = 8.dp),
        ) {
            val left = AXIS_WIDTH.toPx()
            val width = size.width - left - CHART_END.toPx()
            fun x(s: Sample) = left + width * (1f - (now - s.atMs).toFloat() / window)
            fun y(v: Float) = size.height * (1f - ((v - range.start) / span).coerceIn(0f, 1f))
            for (tick in axisTicks(range)) {
                val text = measurer.measure(axisText(tick), axisStyle)
                drawLine(scheme.outline.copy(alpha = 0.3f), Offset(left, y(tick)), Offset(left + width, y(tick)), strokeWidth = 1f)
                drawText(
                    text,
                    topLeft = Offset(
                        left - 6.dp.toPx() - text.size.width,
                        (y(tick) - text.size.height / 2f).coerceIn(0f, size.height - text.size.height),
                    ),
                )
            }
            for (line in lines) {
                val path = Path()
                val area = Path()
                var last: Sample? = null
                fun closeArea() {
                    last?.let { area.lineTo(x(it), size.height); area.close() }
                }
                for (s in visible) {
                    val v = line.value(s) ?: continue
                    val from = last?.takeIf { s.atMs - it.atMs <= LinkHistory.GAP_MS }
                    val fromV = from?.let(line.value)
                    if (line.colorOf != null) {
                        if (from != null && fromV != null) {
                            drawLine(line.colorAt(s), Offset(x(from), y(fromV)), Offset(x(s), y(v)), 2.dp.toPx(), StrokeCap.Round)
                        }
                    } else if (from == null) {
                        closeArea()
                        path.moveTo(x(s), y(v))
                        area.moveTo(x(s), size.height)
                        area.lineTo(x(s), y(v))
                    } else {
                        path.lineTo(x(s), y(v))
                        area.lineTo(x(s), y(v))
                    }
                    last = s
                }
                if (line.colorOf == null) {
                    closeArea()
                    drawPath(area, Brush.verticalGradient(listOf(line.color.copy(alpha = 0.3f), Color.Transparent)))
                }
                drawPath(path, line.color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
                last?.let { s -> line.value(s)?.let { drawCircle(line.colorAt(s), 3.dp.toPx(), Offset(x(s), y(it))) } }
            }
            shown?.let { s ->
                drawLine(scheme.onSurfaceVariant, Offset(x(s), 0f), Offset(x(s), size.height), strokeWidth = 1.dp.toPx())
                for (line in lines) line.value(s)?.let { drawCircle(line.colorAt(s), 4.dp.toPx(), Offset(x(s), y(it))) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = AXIS_WIDTH, end = CHART_END)) {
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

private val AXIS_WIDTH = 36.dp
private val CHART_END = 10.dp

private fun axisText(v: Float) = (if (v % 1f == 0f) "%.0f" else "%.1f").format(Locale.US, v).replace('.', ',').replace('-', '\u2212')

/** «5,2 МБ», «1,3 ГБ». */
private fun megabytes(mb: Double): String =
    (if (mb >= 1024) "%.1f ГБ".format(Locale.US, mb / 1024) else if (mb >= 100) "%.0f МБ".format(Locale.US, mb) else "%.1f МБ".format(Locale.US, mb)).replace('.', ',')

private fun mbit(v: Float) = (if (v >= 10) "%.0f" else "%.1f").format(v).replace('.', ',')

/** Скорость через VPN. */
@Composable
internal fun SpeedSection() {
    val samples by LinkHistory.samples.collectAsState()
    var window by remember { mutableLongStateOf(DEFAULT_CHART_WINDOW_MS) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    val top = samples.filter { now - it.atMs <= window }.maxOfOrNull { maxOf(it.downMbit, it.upMbit) } ?: 0f
    val session by SessionTracker.state.collectAsState()
    val last = samples.lastOrNull()?.takeIf { session.active && now - it.atMs < 3 * LinkHistory.STEP_MS }
    val down = remember(last, session) { SessionTracker.downMb() }
    val up = remember(last, session) { SessionTracker.upMb() }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatBox("↓ Получено", megabytes(down), last?.let { "${mbit(it.downMbit)} Мбит/с" }.orEmpty(), DownColor)
        StatBox("↑ Отправлено", megabytes(up), last?.let { "${mbit(it.upMbit)} Мбит/с" }.orEmpty(), UpColor)
    }
    ChartRange(window) { window = it }
    HistoryChart(
        "Скорость", samples, now, window,
        listOf(ChartLine(DownColor) { it.downMbit }, ChartLine(UpColor) { it.upMbit }),
        0f..maxOf(1f, top * 1.1f),
        { "↓ ${mbit(it.downMbit)} · ↑ ${mbit(it.upMbit)} Мбит/с" },
        summary = "до ${mbit(top)} Мбит/с",
    )
    ColorLegend(listOf(DownColor to "Получено", UpColor to "Отправлено"))
}
