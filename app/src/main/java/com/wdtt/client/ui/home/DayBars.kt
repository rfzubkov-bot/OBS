package com.wdtt.client.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

internal fun dayName(start: Long): String = SimpleDateFormat("d MMMM", Locale("ru")).format(Date(start))

/** «Сегодня» или «Чт, 24 декабря». */
internal fun dayTitle(start: Long, today: Boolean): String =
    if (today) "Сегодня"
    else SimpleDateFormat("EE, d MMMM", Locale("ru")).format(Date(start)).replaceFirstChar { it.uppercase() }

/** Начала [count] последних дней, от сегодняшнего назад. */
internal fun lastDays(now: Long, count: Int): List<Long> {
    val c = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    return List(count) { c.timeInMillis.also { c.add(Calendar.DAY_OF_YEAR, -1) } }
}

/** День: доли высоты столбика снизу вверх. */
internal class DayBar(val start: Long, val parts: List<Pair<Color, Float>>)

/** Столбики по дням: сдвигаются в сторону, сегодняшний справа; нажатие выбирает день. */
@Composable
internal fun DayBars(bars: List<DayBar>, chosen: Long, label: String, onPick: (Long) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    LazyRow(
        Modifier.fillMaxWidth().semantics { contentDescription = label },
        reverseLayout = true,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        itemsIndexed(bars, key = { _, b -> b.start }) { i, b ->
            val selected = b.start == chosen
            Column(
                Modifier.width(44.dp).clip(RoundedCornerShape(10.dp)).clickable { onPick(b.start) }
                    .semantics { contentDescription = "Столбик: ${dayName(b.start)}" }.padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Canvas(Modifier.width(32.dp).height(104.dp).clip(RoundedCornerShape(6.dp))) {
                    drawRect(scheme.outline.copy(alpha = if (selected) 0.35f else 0.15f))
                    var y = size.height
                    for ((color, share) in b.parts) {
                        if (share <= 0f) continue
                        // Короткий обрыв тоже виден: не тоньше 2 dp.
                        val h = minOf((share * size.height).coerceAtLeast(2.dp.toPx()), y)
                        y -= h
                        drawRect(color.copy(alpha = if (selected) 1f else 0.55f), Offset(0f, y), Size(size.width, h))
                    }
                }
                val number = SimpleDateFormat("d", Locale("ru")).format(Date(b.start))
                Text(
                    number, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) scheme.onSurface else scheme.onSurfaceVariant, maxLines = 1,
                )
                // У первого числа — месяц: иначе не видно, где он сменился.
                Text(
                    if (i == 0) "сегодня" else SimpleDateFormat(if (number == "1") "MMM" else "EE", Locale("ru")).format(Date(b.start)).trimEnd('.'),
                    fontSize = 10.sp, color = scheme.onSurfaceVariant, maxLines = 1, softWrap = false,
                )
            }
        }
    }
}
