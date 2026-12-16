package com.wdtt.client.ui.home

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wdtt.client.NetTypeProbe
import com.wdtt.client.SettingsStore
import com.wdtt.client.lite.TrafficStatsClient
import com.wdtt.client.lite.TrafficStatsClient.Split
import com.wdtt.client.lite.TrafficStatsClient.StatsException
import com.wdtt.client.lite.TrafficStatsClient.Summary
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonSize
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.control.ArdttChoice
import com.wdtt.client.ui.components.control.ArdttChoiceChipRow
import com.wdtt.client.ui.components.control.ArdttSwitchRow
import com.wdtt.client.ui.components.surface.ArdttBottomSheet
import com.wdtt.client.ui.components.surface.ArdttConfirmDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Статистика «Россия / зарубеж». Последняя сводка профиля общая для панели на
 * главном экране и листа «Статистика».
 */
object TrafficStatsUi {
    val open = MutableStateFlow(false)

    /** Профиль → последняя сводка с сервера (или из сохранённого). */
    val latest = MutableStateFlow<Map<String, Summary>>(emptyMap())
    val failure = MutableStateFlow<TrafficStatsClient.Failure?>(null)
    /** Сводка получена с сервера в этом сеансе (не из сохранённого). */
    val live = MutableStateFlow(false)

    fun loadCached(context: Context, profileId: String) {
        if (latest.value.containsKey(profileId)) return
        TrafficStatsClient.cached(context, profileId)?.let { latest.value = latest.value + (profileId to it) }
    }

    suspend fun refresh(context: Context, profileId: String) {
        TrafficStatsClient.fetchMe(context, profileId)
            .onSuccess { latest.value = latest.value + (profileId to it); live.value = true; failure.value = null }
            .onFailure { live.value = false; failure.value = (it as? StatsException)?.failure ?: TrafficStatsClient.Unreachable }
    }
}

private val RussiaColor = Color(0xFF3B82F6)
private val ForeignColor = Color(0xFFF59E0B)
private const val REFRESH_MS = 5 * 60_000L

/** Что показывает панель: всего, скачано или отдано. */
private enum class Flow(val title: String) {
    Total("Всего"), Down("Скачано"), Up("Отдано");

    fun ru(s: Split) = when (this) { Total -> s.ru; Down -> s.ruIn; Up -> s.ruOut }
    fun foreign(s: Split) = when (this) { Total -> s.foreign; Down -> s.foreignIn; Up -> s.foreignOut }
    fun next() = entries[(ordinal + 1) % entries.size]
}

private fun periodLine(s: Summary): String {
    val since = TrafficStatsClient.sinceTitle(s.periodStart)
    return if (since.isNotBlank()) "Период $since" else TrafficStatsClient.monthTitle(s.month)
}

/**
 * Панель на главном экране (2.2.19): трафик текущего профиля за период, Россия /
 * зарубеж. Нажатие переключает «Всего / Скачано / Отдано», стрелка — подробности.
 */
@Composable
fun ProfileTrafficPanel(profileId: String, running: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val all by TrafficStatsUi.latest.collectAsState()
    val failure by TrafficStatsUi.failure.collectAsState()
    var flow by remember { mutableStateOf(Flow.Total) }

    LaunchedEffect(profileId) { TrafficStatsUi.loadCached(context, profileId) }
    LaunchedEffect(profileId, running) {
        if (!running || profileId.isBlank()) return@LaunchedEffect
        delay(3_000) // туннель только поднялся — вход в API ещё открывается
        while (true) {
            TrafficStatsUi.refresh(context, profileId)
            delay(REFRESH_MS)
        }
    }
    val s = all[profileId]
    if (s == null && failure == TrafficStatsClient.NotSupported) return // сервер без статистики — панели нет

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(scheme.surfaceVariant)
            .clickable(enabled = s != null) { flow = flow.next() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (s == null) "Трафик профиля" else "Трафик профиля · ${flow.title.lowercase()}",
                style = MaterialTheme.typography.labelLarge, color = scheme.onSurface,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier.clip(RoundedCornerShape(8.dp)).clickable { TrafficStatsUi.open.value = true }.padding(start = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Подробнее", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
        if (s == null) {
            Text("Данные появятся после подключения.", fontSize = 12.sp, color = scheme.onSurfaceVariant)
            return@Column
        }
        val ru = flow.ru(s.split)
        val fo = flow.foreign(s.split)
        SplitBar(ru, fo)
        Row(Modifier.fillMaxWidth()) {
            Legend("Россия", ru, ru + fo, RussiaColor, Modifier.weight(1f))
            Legend("Зарубеж", fo, ru + fo, ForeignColor, Modifier.weight(1f), end = true)
        }
        Text(
            periodLine(s) + " · мобильный интернет",
            fontSize = 11.sp, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Полоса Россия / зарубеж с плавным переходом. */
@Composable
private fun SplitBar(ru: Long, foreign: Long, modifier: Modifier = Modifier, height: Int = 10) {
    val track = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
    val total = ru + foreign
    val target = if (total <= 0) 0f else ru.toFloat() / total
    val share by animateFloatAsState(target, tween(450), label = "split")
    Canvas(modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(50))) {
        if (total <= 0) {
            drawRect(track)
            return@Canvas
        }
        val gap = if (share in 0.001f..0.999f) 2.dp.toPx() else 0f
        val w = size.width * share
        drawRect(RussiaColor, size = Size((w - gap / 2).coerceAtLeast(0f), size.height))
        drawRect(ForeignColor, topLeft = Offset(w + gap / 2, 0f), size = Size((size.width - w - gap / 2).coerceAtLeast(0f), size.height))
    }
}

@Composable
private fun Legend(title: String, part: Long, total: Long, color: Color, modifier: Modifier = Modifier, end: Boolean = false) {
    Row(modifier, horizontalArrangement = if (end) Arrangement.End else Arrangement.Start, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(
            "$title ${TrafficStatsClient.gb(part)} · ${TrafficStatsClient.percent(part, total)}%",
            fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
        )
    }
}

/** «Статистика»: текущий профиль за период, мобильный интернет через VPN. */
@Composable
fun TrafficStatsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val running by com.wdtt.client.TunnelManager.running.collectAsState()
    val all by TrafficStatsUi.latest.collectAsState()
    val failure by TrafficStatsUi.failure.collectAsState()
    val live by TrafficStatsUi.live.collectAsState()
    var profileId by remember { mutableStateOf<String?>(null) }
    var network by remember { mutableStateOf(NetTypeProbe.current(context)) }
    var token by remember { mutableStateOf<String?>(null) }
    var clientsOpen by remember { mutableStateOf(false) }

    LaunchedEffect(running) {
        val id = runCatching { SettingsStore(context).currentProfileId.first() }.getOrDefault("")
        profileId = id
        TrafficStatsUi.loadCached(context, id)
        token = TrafficStatsClient.adminToken(context)
        while (true) {
            network = NetTypeProbe.current(context)
            TrafficStatsUi.refresh(context, id)
            if (!running) break
            delay(REFRESH_MS)
        }
    }

    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp)) {
        Text("Статистика", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        val s = profileId?.let { all[it] }
        if (s == null) {
            Text(
                when (failure) {
                    TrafficStatsClient.NotSupported -> "Сервер не ведёт статистику трафика."
                    TrafficStatsClient.NoTunnel, null -> "Данные появятся после подключения."
                    TrafficStatsClient.Unreachable -> "Сервер не ответил."
                },
                style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant,
            )
        } else {
            Text(periodLine(s), style = MaterialTheme.typography.titleMedium)
            Text("Всего: ${TrafficStatsClient.gb(s.split.total)}", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold))
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                ShareRing("Россия", s.split.ru, s.split.total, RussiaColor, s.split.ruIn, s.split.ruOut)
                ShareRing("Зарубеж", s.split.foreign, s.split.total, ForeignColor, s.split.foreignIn, s.split.foreignOut)
            }
            Text(
                "Учтён только мобильный интернет через VPN." + if (s.autoReset) " Счёт начинается заново 1-го числа." else "",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            )
            val updated = if (s.updatedSec > 0) SimpleDateFormat("d MMMM, HH:mm", Locale("ru")).format(Date(s.updatedSec * 1000)) else "—"
            Text(
                "Обновлено: $updated" + if (live) "" else "\nСохранённые данные: VPN не подключён.",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            )
        }
        Text(
            when (network) {
                NetTypeProbe.CELL -> "Сейчас: мобильная сеть — учитывается."
                NetTypeProbe.WIFI -> "Сейчас: Wi‑Fi — не учитывается."
                "" -> "Сейчас: сети нет."
                else -> "Сейчас: другая сеть — не учитывается."
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (network == NetTypeProbe.CELL) scheme.onSurface else scheme.onSurfaceVariant,
        )
        token?.let { t ->
            if (!clientsOpen) {
                ArdttButton(
                    text = "Клиенты",
                    variant = ArdttButtonVariant.Tonal,
                    onClick = { clientsOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                ClientsSection(t)
            }
        }
    }
}

@Composable
private fun ShareRing(title: String, part: Long, total: Long, color: Color, down: Long, up: Long) {
    val scheme = MaterialTheme.colorScheme
    val pct = TrafficStatsClient.percent(part, total)
    val sweep by animateFloatAsState(if (total > 0) 360f * part / total else 0f, tween(600), label = "ring")
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) {
            val track = scheme.surfaceVariant
            Canvas(Modifier.size(104.dp)) {
                val w = 10.dp.toPx()
                val arc = Size(size.width - w, size.height - w)
                val tl = Offset(w / 2, w / 2)
                drawArc(track, -90f, 360f, false, tl, arc, style = Stroke(w))
                if (sweep > 0f) drawArc(color, -90f, sweep, false, tl, arc, style = Stroke(w, cap = StrokeCap.Round))
            }
            Text("$pct%", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
        }
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(TrafficStatsClient.gb(part), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        Text("↓ ${TrafficStatsClient.gb(down)}  ↑ ${TrafficStatsClient.gb(up)}", fontSize = 11.sp, color = scheme.onSurfaceVariant)
    }
}

private fun methodTitle(m: String) = when (m) { "ip" -> "по IP"; "domain" -> "по домену"; else -> "комбинированный" }

private fun dateShort(sec: Long) = if (sec <= 0) "—" else SimpleDateFormat("d MMM", Locale("ru")).format(Date(sec * 1000))

/** Что сбросить: один ключ или все. */
private data class ResetTarget(val id: String?, val label: String)

/**
 * «Клиенты» для владельца сервера (2.2.19): каждый ключ — Россия / зарубеж,
 * скачано / отдано, сброс вручную, автосброс 1-го числа, архив сбросов.
 */
@Composable
private fun ClientsSection(token: String) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var method by remember { mutableStateOf<String?>(null) }
    var data by remember { mutableStateOf<TrafficStatsClient.AllStats?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    var confirm by remember { mutableStateOf<ResetTarget?>(null) }
    var busy by remember { mutableStateOf(false) }
    var historyOpen by remember { mutableStateOf(false) }

    fun failText(t: Throwable) = when ((t as? StatsException)?.failure) {
        TrafficStatsClient.NoTunnel -> "Список доступен при подключении к этому серверу."
        TrafficStatsClient.NotSupported -> "Сервер не ведёт статистику трафика. Обновите сервер."
        else -> "Сервер не ответил или не принял токен."
    }

    LaunchedEffect(reload) {
        TrafficStatsClient.fetchAll(token)
            .onSuccess { data = it; error = null; if (method == null) method = it.primary.ifBlank { "combined" } }
            .onFailure { error = failText(it) }
    }

    Text("Клиенты", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant) }
    val d = data ?: return
    val m = method ?: d.primary

    ArdttSwitchRow(
        title = "Сбрасывать 1-го числа",
        subtitle = "В 00:00 счёт всех клиентов начинается с нуля. Прошлый период сохраняется в архиве.",
        checked = d.autoReset,
        enabled = !busy,
        onCheckedChange = { on ->
            busy = true
            scope.launch {
                TrafficStatsClient.setAutoReset(token, on)
                    .onSuccess { data = d.copy(autoReset = it) }
                    .onFailure { error = failText(it) }
                busy = false
            }
        },
    )
    ArdttChoiceChipRow(
        choices = listOf(ArdttChoice("ip", "По IP"), ArdttChoice("domain", "По домену"), ArdttChoice("combined", "Комбин.")),
        selected = m,
        onSelect = { method = it },
    )
    Text(
        "Клиенты видят способ «${methodTitle(d.primary)}». ↓ — скачано, ↑ — отдано.",
        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
    )
    if (d.configs.isEmpty()) {
        Text("Данных пока нет.", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    }
    d.configs.sortedByDescending { it.methods[m]?.total ?: 0L }.forEach { c ->
        ClientRow(c, m, onReset = { confirm = ResetTarget(c.id, c.label) }, resetEnabled = !busy)
    }
    if (d.configs.size > 1) {
        ArdttButton(
            text = "Сбросить всех",
            variant = ArdttButtonVariant.Outlined,
            enabled = !busy,
            onClick = { confirm = ResetTarget(null, "всех клиентов") },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (d.history.isNotEmpty()) {
        ArdttButton(
            text = if (historyOpen) "Скрыть архив" else "Архив сбросов (${d.history.size})",
            variant = ArdttButtonVariant.Tonal,
            onClick = { historyOpen = !historyOpen },
            modifier = Modifier.fillMaxWidth(),
        )
        if (historyOpen) d.history.forEach { p ->
            val sp = p.methods[m] ?: Split(0, 0, 0)
            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text("${p.label} · ${dateShort(p.start)} – ${dateShort(p.end)}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "Всего ${TrafficStatsClient.gb(sp.total)} · Россия ${TrafficStatsClient.gb(sp.ru)} (${TrafficStatsClient.percent(sp.ru, sp.total)}%) · " +
                        "Зарубеж ${TrafficStatsClient.gb(sp.foreign)} (${TrafficStatsClient.percent(sp.foreign, sp.total)}%)",
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                )
            }
        }
    }

    confirm?.let { target ->
        ArdttConfirmDialog(
            title = "Сбросить статистику?",
            body = if (target.id == null) "Счёт всех клиентов начнётся с нуля. Текущие данные сохранятся в архиве."
            else "Счёт клиента «${target.label}» начнётся с нуля. Текущие данные сохранятся в архиве.",
            confirmText = "Сбросить",
            busy = busy,
            onDismiss = { confirm = null },
            onConfirm = {
                busy = true
                scope.launch {
                    TrafficStatsClient.reset(token, target.id)
                        .onSuccess { reload++ }
                        .onFailure { error = failText(it) }
                    busy = false
                    confirm = null
                }
            },
        )
    }
}

@Composable
private fun ClientRow(c: TrafficStatsClient.Period, method: String, onReset: () -> Unit, resetEnabled: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val sp = c.methods[method] ?: Split(0, 0, 0)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(scheme.surfaceVariant).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(c.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${TrafficStatsClient.gb(sp.total)} · ${TrafficStatsClient.sinceTitle(c.start).ifBlank { "текущий период" }}",
                    fontSize = 12.sp, color = scheme.onSurfaceVariant,
                )
            }
            ArdttButton(
                text = "Сбросить",
                variant = ArdttButtonVariant.Outlined,
                size = ArdttButtonSize.Compact,
                enabled = resetEnabled && sp.total > 0,
                onClick = onReset,
            )
        }
        SplitBar(sp.ru, sp.foreign, height = 8)
        FlowLine("Россия", RussiaColor, sp.ru, sp.total, sp.ruIn, sp.ruOut)
        FlowLine("Зарубеж", ForeignColor, sp.foreign, sp.total, sp.foreignIn, sp.foreignOut)
    }
}

@Composable
private fun FlowLine(title: String, color: Color, part: Long, total: Long, down: Long, up: Long) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(
            "$title ${TrafficStatsClient.gb(part)} (${TrafficStatsClient.percent(part, total)}%)",
            fontSize = 12.sp, fontWeight = FontWeight.Medium, color = scheme.onSurface, modifier = Modifier.widthIn(min = 150.dp),
        )
        Text("↓ ${TrafficStatsClient.gb(down)}  ↑ ${TrafficStatsClient.gb(up)}", fontSize = 12.sp, color = scheme.onSurfaceVariant)
    }
}
