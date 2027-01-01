package com.wdtt.client.ui.home

import com.wdtt.client.ui.rememberFold
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.StreamInfo
import com.wdtt.client.ui.minimal.MCard
import com.wdtt.client.ui.minimal.MLabel
import com.wdtt.client.ui.minimal.MMeter
import com.wdtt.client.ui.minimal.MPill
import com.wdtt.client.ui.minimal.Mini
import com.wdtt.client.ui.minimal.PillStyle
import kotlinx.coroutines.delay

/** «1:02:03» — время с [sinceMs], тикает раз в секунду. */
@Composable
internal fun rememberElapsed(sinceMs: Long, running: Boolean): String {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(sinceMs, running) {
        while (running && sinceMs > 0) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    if (!running || sinceMs <= 0) return "0:00"
    val s = ((now - sinceMs) / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

private fun mb(v: Double?): String = when {
    v == null -> "—"
    v >= 1024 -> "%.1f ГБ".format(v / 1024)
    v >= 10 -> "%.0f МБ".format(v)
    else -> "%.1f МБ".format(v)
}

/**
 * 2.2.71: карточка «Время в сети». Свёрнута — время и трафик; по нажатию раскрывается:
 * график пинга (листается пальцем, столбик нажимается), потоки TCP/UDP, потери и кнопки
 * «Подробнее» и «Статистика».
 */
@Composable
internal fun NetTimeCard(
    connected: Boolean,
    sinceMs: Long,
    downMb: Double?,
    upMb: Double?,
    streams: StreamInfo,
    pings: List<com.wdtt.client.PingPoint>,
    planned: Int,
    onDetails: () -> Unit,
    onStats: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = Mini.palette()
    var open by rememberFold()
    val elapsed = rememberElapsed(sinceMs, connected)
    val density = androidx.compose.ui.platform.LocalDensity.current
    MCard(
        modifier.fillMaxWidth()
            // Свайп вниз сворачивает карточку, вверх — раскрывает (нажатие тоже работает).
            .pointerInput(Unit) {
                var dy = 0f
                val step = with(density) { 36.dp.toPx() }
                detectVerticalDragGestures(
                    onDragStart = { dy = 0f },
                    onDragEnd = {
                        if (dy > step) open = false else if (dy < -step) open = true
                    },
                ) { change, amount -> change.consume(); dy += amount }
            },
        padding = 12.dp,
        onClick = { open = !open },
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                MLabel("Время в сети")
                Text(elapsed, color = p.accent, fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
            }
            Column(horizontalAlignment = Alignment.End) {
                Row {
                    Text("↓ ${mb(downMb)}", color = p.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text("  ↑ ${mb(upMb)}", color = p.muted, fontSize = 13.sp)
                }
                MLabel(if (open) "свернуть ▴" else "подробнее ▾", modifier = Modifier.padding(top = 3.dp))
            }
        }
        AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column(Modifier.padding(top = 12.dp)) {
                MLabel("Пинг · последние замеры")
                PingChart(pings, Modifier.padding(top = 6.dp, bottom = 10.dp))
                if (streams.known) {
                    val total = (streams.tcp + streams.udp + streams.direct).coerceAtLeast(1)
                    val plan = planned.coerceAtLeast(total)
                    MMeter("TCP · потоки", "${streams.tcp}", streams.tcp.toFloat() / plan)
                    MMeter("UDP · потоки", "${streams.udp}", streams.udp.toFloat() / plan)
                    if (streams.direct > 0) {
                        MMeter("Напрямую к серверу · потоки", "${streams.direct}", streams.direct.toFloat() / plan)
                    }
                    streams.lossPct?.let { loss ->
                        MMeter("Потери к серверу", "%.1f %%".format(loss), (loss / 10.0).toFloat(), accent = loss >= 3.0)
                    }
                    Text(
                        streams.split?.let { "Дробление TURN: включено, раздроблено запросов — $it" } ?: "Дробление TURN: выключено",
                        color = if ((streams.split ?: 0) > 0) p.accent else p.muted,
                        fontSize = 11.sp, modifier = Modifier.padding(bottom = 8.dp),
                    )
                } else if (connected) {
                    Text(
                        "Потоки TCP/UDP и потери появятся, когда клиент пришлёт статистику.",
                        color = p.muted, fontSize = 11.sp, modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MPill("Подробнее", onDetails, Modifier.weight(1f), style = PillStyle.Light)
                    MPill("Статистика", onStats, Modifier.weight(1f))
                }
            }
        }
    }
}

/** Широкий график пинга: листается пальцем, нажатый столбик показывает значение и время замера. */
@Composable
internal fun PingChart(pings: List<com.wdtt.client.PingPoint>, modifier: Modifier = Modifier) {
    val p = Mini.palette()
    if (pings.isEmpty()) {
        Box(modifier.fillMaxWidth().height(96.dp).clip(RoundedCornerShape(12.dp)).background(p.track), contentAlignment = Alignment.Center) {
            Text("замеров пока нет", color = p.muted, fontSize = 11.sp)
        }
        return
    }
    val values = pings.map { it.ms }
    val max = (values.maxOrNull() ?: 1L).coerceAtLeast(50L).toFloat()
    var picked by remember { mutableStateOf<Int?>(null) }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (pings.size - 1).coerceAtLeast(0))
    LaunchedEffect(pings.size) { if (picked == null) state.animateScrollToItem((pings.size - 1).coerceAtLeast(0)) }
    val time = remember { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("ru")) }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            val shown = picked?.let { pings.getOrNull(it) } ?: pings.last()
            Text(
                "${shown.ms} мс · ${time.format(java.util.Date(shown.at))}",
                color = p.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
            )
            Text(
                "мин ${values.min()} · макс ${values.max()} · ср ${values.average().toLong()}",
                color = p.muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        LazyRow(
            state = state,
            modifier = Modifier.fillMaxWidth().height(96.dp).padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            itemsIndexed(pings) { i, pt ->
                val on = picked == i || (picked == null && i == pings.lastIndex)
                Box(
                    Modifier.width(24.dp).fillMaxHeight().clip(RoundedCornerShape(6.dp)).background(p.track)
                        .clickable { picked = if (picked == i) null else i },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        Modifier.fillMaxWidth().fillMaxHeight((pt.ms / max).coerceIn(0.06f, 1f)).clip(RoundedCornerShape(6.dp))
                            .background(if (on) p.accent else p.line),
                    )
                }
            }
        }
    }
}

/** Строка с переключателем в стиле минимализма (RAW, пауза при слабой сети на главной). */
@Composable
internal fun MiniSwitchRow(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = Mini.palette()
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = p.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(hint, color = p.muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(10.dp))
        com.wdtt.client.ui.components.control.LiteSwitch(checked = checked, onCheckedChange = { haptics.toggle(it); onChange(it) })
    }
}
