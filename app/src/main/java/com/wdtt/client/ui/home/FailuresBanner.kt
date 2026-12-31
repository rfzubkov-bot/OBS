package com.wdtt.client.ui.home

import android.content.Context
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wdtt.client.lite.AppUpdate
import com.wdtt.client.lite.BackgroundGuard
import com.wdtt.client.lite.Incidents
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.ReportDigest
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonSize
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Одна причина в плашке: что сделать и, если можно из приложения, кнопка. */
data class Fix(val title: String, val steps: String, val button: String? = null, val action: () -> Unit = {})

private const val PREFS = "obs_failures_banner"
private const val KEY_SEEN = "seen"

private data class Day(val causes: List<ReportDigest.Cause>, val last: String, val raw: Boolean, val weakPause: Boolean)

private suspend fun today(context: Context): Day? = withContext(Dispatchers.IO) {
    val from = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US).format(Date(System.currentTimeMillis() - 24 * 3600_000L))
    val lines = Incidents.read(context, from).lines()
    val last = ReportDigest.lastStamp(lines)
    val seen = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SEEN, "").orEmpty()
    if (last.isEmpty() || last <= seen) return@withContext null
    val lite = LiteSettings(context)
    Day(ReportDigest.causes(lines, Build.MANUFACTURER), last, lite.obsRaw.first(), lite.pauseOnWeak.first())
}

/**
 * «За сутки были сбои»: показывается при открытии приложения, если они были. Смахнуть (вверх или
 * вбок) — не показывать, пока не случится новый сбой.
 */
@Composable
fun FailuresBanner(onOpenProfiles: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var day by remember { mutableStateOf<Day?>(null) }
    val update by AppUpdate.available.collectAsState()
    val hint by BackgroundGuard.hint.collectAsState()
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) scope.launch { day = today(context) }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val d = day ?: return
    if (update != null || hint != null) return
    val lite = remember { LiteSettings(context) }
    val fixes = d.causes.map { c ->
        val title = "${c.title} — ${c.count}"
        when (c.kind) {
            ReportDigest.Kind.Killed -> {
                val restricted = BackgroundGuard.batteryRestricted(context)
                val h = BackgroundGuard.hintFor(BackgroundGuard.brand(Build.MANUFACTURER), restricted)
                Fix(title, h.text, "Открыть настройки") { BackgroundGuard.openSettings(context, h) }
            }
            ReportDigest.Kind.Weak -> Fix(
                title,
                "Если связь нужна и на 2G, выключите паузу. Скорость на 2G будет низкой.",
                "Выключить паузу".takeIf { d.weakPause },
            ) { scope.launch { lite.savePauseOnWeak(false); day = d.copy(weakPause = false) } }
            ReportDigest.Kind.NoNetwork, ReportDigest.Kind.Turn -> Fix(
                title,
                "1. Подключитесь к Wi‑Fi, если он есть.\n2. Нет Wi‑Fi — отойдите к окну или выйдите на улицу.\n" +
                    "3. Включите и выключите авиарежим: телефон найдёт вышку заново.",
            )
            ReportDigest.Kind.KeyServer -> Fix(title, "Выберите другой ключ или добавьте подписку.", "Открыть «Профили»", onOpenProfiles)
            ReportDigest.Kind.Connect -> Fix(
                title,
                "«Профили» → «Настройки подключения» → «Канал входа»: попробуйте другой.",
                "Открыть «Профили»",
                onOpenProfiles,
            )
            ReportDigest.Kind.Stall, ReportDigest.Kind.Other -> Fix(title, c.advice)
        }
    }.toMutableList()
    val heavy = d.causes.any { it.kind == ReportDigest.Kind.Killed || it.kind == ReportDigest.Kind.Stall }
    if (!d.raw && heavy) {
        fixes += Fix(
            "Включите режим RAW",
            "Ключи ОБС пойдут без WireGuard: меньше нагрузка на телефон. VPN переподключится сам.",
            "Включить RAW",
        ) {
            scope.launch {
                lite.saveObsRaw(true)
                if (com.wdtt.client.TunnelManager.running.value) com.wdtt.client.TunnelControl.restart(context)
                day = d.copy(raw = true)
            }
        }
    }
    AnimatedVisibility(visible = true, enter = fadeIn() + slideInVertically { -it }, exit = fadeOut(), modifier = modifier) {
        FailuresCard(d.causes.sumOf { it.count }, fixes) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SEEN, d.last).apply()
            day = null
        }
    }
}

@Composable
fun FailuresCard(total: Int, fixes: List<Fix>, onDismiss: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val x = remember { Animatable(0f) }
    val y = remember { Animatable(0f) }
    val colors = MaterialTheme.colorScheme
    val muted = colors.onSurfaceVariant
    val swipe = Modifier.pointerInput(Unit) {
        val far = 80.dp.toPx()
        detectDragGestures(
            onDragEnd = {
                if (abs(x.value) > far || y.value < -far / 2) onDismiss()
                else scope.launch { launch { x.animateTo(0f) }; y.animateTo(0f) }
            },
        ) { change, drag ->
            change.consume()
            scope.launch { x.snapTo(x.value + drag.x); y.snapTo((y.value + drag.y).coerceAtMost(0f)) }
        }
    }
    Column(
        Modifier
            .windowInsetsPadding(WindowInsets.statusBars)
            .offset { IntOffset(x.value.roundToInt(), y.value.roundToInt()) }
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .widthIn(max = 480.dp)
            .fillMaxWidth()
            .shadow(12.dp, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .background(colors.surface)
            .border(1.5.dp, colors.outlineVariant, RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            swipe.fillMaxWidth().clickable(role = androidx.compose.ui.semantics.Role.Button) { open = !open },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("За сутки были сбои: $total", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                Text("нажмите, чтобы разобраться · смахните, чтобы убрать", style = MaterialTheme.typography.bodySmall, color = muted)
            }
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) "Свернуть" else "Развернуть", tint = muted)
        }
        if (open) {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                fixes.forEach { f ->
                    Column(
                        Modifier.fillMaxWidth().clickable { picked = if (picked == f.title) null else f.title },
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(f.title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface, modifier = Modifier.weight(1f))
                            Text(if (picked == f.title) "скрыть" else "что сделать", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                        }
                        if (picked == f.title) {
                            Text(f.steps, style = MaterialTheme.typography.bodySmall, color = muted)
                            f.button?.let { ArdttButton(text = it, size = ArdttButtonSize.Compact, onClick = f.action, modifier = Modifier.fillMaxWidth()) }
                        }
                    }
                }
            }
        }
    }
}
