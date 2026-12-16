package com.wdtt.client.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wdtt.client.NetTypeProbe
import com.wdtt.client.lite.TrafficStatsClient
import com.wdtt.client.lite.TrafficStatsClient.StatsException
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.control.ArdttChoice
import com.wdtt.client.ui.components.control.ArdttChoiceChipRow
import com.wdtt.client.ui.components.surface.ArdttBottomSheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Открыть «Статистику» из любого места (плитка трафика, настройки). */
object TrafficStatsUi {
    val open = MutableStateFlow(false)
}

private val RussiaColor = Color(0xFF3B82F6)
private val ForeignColor = Color(0xFFF59E0B)
private const val REFRESH_MS = 5 * 60_000L

/** «Статистика»: трафик за месяц по мобильному интернету через VPN, Россия / зарубеж (2.2.18). */
@Composable
fun TrafficStatsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val running by com.wdtt.client.TunnelManager.running.collectAsState()
    var summary by remember { mutableStateOf(TrafficStatsClient.cached(context)) }
    var live by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<TrafficStatsClient.Failure?>(null) }
    var network by remember { mutableStateOf(NetTypeProbe.current(context)) }
    var token by remember { mutableStateOf<String?>(null) }
    var clientsOpen by remember { mutableStateOf(false) }

    // При открытии и раз в 5 минут, пока туннель подключён.
    LaunchedEffect(running) {
        token = TrafficStatsClient.adminToken(context)
        while (true) {
            network = NetTypeProbe.current(context)
            TrafficStatsClient.fetchMe(context)
                .onSuccess { summary = it; live = true; failure = null }
                .onFailure { live = false; failure = (it as? StatsException)?.failure ?: TrafficStatsClient.Unreachable }
            if (!running) break
            delay(REFRESH_MS)
        }
    }

    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp)) {
        Text("Статистика", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        val s = summary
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
            Text(TrafficStatsClient.monthTitle(s.month), style = MaterialTheme.typography.titleMedium)
            Text("Всего за месяц: ${TrafficStatsClient.gb(s.split.total)}", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold))
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                ShareRing("Россия", s.split.ru, s.split.total, RussiaColor)
                ShareRing("Зарубеж", s.split.foreign, s.split.total, ForeignColor)
            }
            Text("Учтён только мобильный интернет через VPN.", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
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
private fun ShareRing(title: String, part: Long, total: Long, color: Color) {
    val scheme = MaterialTheme.colorScheme
    val pct = TrafficStatsClient.percent(part, total)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) {
            val track = scheme.surfaceVariant
            Canvas(Modifier.size(104.dp)) {
                val w = 10.dp.toPx()
                val arc = Size(size.width - w, size.height - w)
                val tl = Offset(w / 2, w / 2)
                drawArc(track, -90f, 360f, false, tl, arc, style = Stroke(w))
                if (total > 0) drawArc(color, -90f, 360f * part / total, false, tl, arc, style = Stroke(w, cap = StrokeCap.Round))
            }
            Text("$pct%", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
        }
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(TrafficStatsClient.gb(part), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    }
}

/** «Клиенты» для владельца сервера: все ключи, способ, месяц из архива. */
@Composable
private fun ClientsSection(token: String) {
    val scheme = MaterialTheme.colorScheme
    var month by remember { mutableStateOf<String?>(null) }
    var method by remember { mutableStateOf<String?>(null) }
    var data by remember { mutableStateOf<TrafficStatsClient.AllStats?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(month) {
        TrafficStatsClient.fetchAll(token, month)
            .onSuccess { data = it; error = null; if (method == null) method = it.primary.ifBlank { "combined" } }
            .onFailure {
                error = when ((it as? StatsException)?.failure) {
                    TrafficStatsClient.NoTunnel -> "Список доступен при подключении к этому серверу."
                    TrafficStatsClient.NotSupported -> "Сервер не ведёт статистику трафика."
                    else -> "Сервер не ответил или не принял токен."
                }
            }
    }
    Text("Клиенты", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant) }
    val d = data ?: return
    val m = method ?: d.primary
    ArdttChoiceChipRow(
        choices = listOf(
            ArdttChoice("ip", "По IP"),
            ArdttChoice("domain", "По домену"),
            ArdttChoice("combined", "Комбин."),
        ),
        selected = m,
        onSelect = { method = it },
    )
    if (d.months.size > 1) {
        d.months.take(6).chunked(3).forEach { row ->
            ArdttChoiceChipRow(
                choices = row.map { ArdttChoice(it, TrafficStatsClient.monthTitle(it)) },
                selected = d.month,
                onSelect = { month = it },
            )
        }
    } else {
        Text(TrafficStatsClient.monthTitle(d.month), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    }
    if (d.primary.isNotBlank()) {
        Text("Основной способ сервера: " + when (d.primary) { "ip" -> "по IP"; "domain" -> "по домену"; else -> "комбинированный" } + ".",
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    }
    if (d.configs.isEmpty()) {
        Text("За этот месяц данных нет.", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    }
    d.configs.sortedByDescending { it.methods[m]?.total ?: 0L }.forEach { c ->
        val sp = c.methods[m] ?: TrafficStatsClient.Split(0, 0, 0)
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text(c.label, style = MaterialTheme.typography.titleSmall)
            Text(
                "Всего ${TrafficStatsClient.gb(sp.total)} · Россия ${TrafficStatsClient.gb(sp.ru)} (${TrafficStatsClient.percent(sp.ru, sp.total)}%) · " +
                    "Зарубеж ${TrafficStatsClient.gb(sp.foreign)} (${TrafficStatsClient.percent(sp.foreign, sp.total)}%)",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            )
        }
    }
}
