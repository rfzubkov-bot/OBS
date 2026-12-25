package com.wdtt.client.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wdtt.client.lite.AppUpdate
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.RawLog
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonSize
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * A new version found by the update check installs itself; the card over the screen shows it, with
 * «Обновить» (download and install) and «Отложить» (hidden for a day, for this
 * version). Every user sees it, not only those who open the settings.
 */
@Composable
fun UpdateBanner(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lite = remember { LiteSettings(context) }
    val release by AppUpdate.available.collectAsState()
    val postponed by lite.updatePostponed.collectAsState(null)
    var progress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val r = release
    val hidden = r == null || postponed?.let { (v, until) -> v == r.version && System.currentTimeMillis() < until } == true

    suspend fun install(rel: AppUpdate.Release) {
        error = null
        progress = 0f
        AppUpdate.download(context, rel).collect { d ->
            when (d) {
                is AppUpdate.Download.Progress -> progress = d.fraction
                is AppUpdate.Download.Done -> {
                    // Установка закрывает приложение и оборвала бы установку сервера.
                    com.wdtt.client.servers.SshDeployer.progress.first { !it.running }
                    AppUpdate.markAuto(context, rel.version)
                    progress = null
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { com.wdtt.client.lite.AppUpdateWorker.installSilently(context, d.file, rel.version) }
                    }.onFailure { AppUpdate.install(context, d.file) }
                }
                is AppUpdate.Download.Error -> { progress = null; error = d.message }
            }
        }
    }

    // 2.2.45: найденная версия скачивается и ставится сама.
    LaunchedEffect(r?.version) {
        val rel = r ?: return@LaunchedEffect
        val later = lite.updatePostponed.first()
        if (later != null && later.first == rel.version && System.currentTimeMillis() < later.second) return@LaunchedEffect
        if (progress != null || !AppUpdate.autoDue(context, rel.version)) return@LaunchedEffect
        if (!AppUpdate.canInstall(context)) {
            error = "Для обновления нужно разрешение на установку приложений."
            return@LaunchedEffect
        }
        RawLog.add("[UPDATE] автоматическая загрузка ${rel.version}")
        install(rel)
    }

    AnimatedVisibility(
        visible = !hidden,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier,
    ) {
        val rel = r ?: return@AnimatedVisibility
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .shadow(12.dp, RoundedCornerShape(20.dp))
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Доступна версия ${rel.version}", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
            val notes = rel.notes.lines().map { it.trim() }.filter { it.isNotEmpty() }.take(3).joinToString("\n")
            if (notes.isNotEmpty()) {
                Text(notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4)
            }
            progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ToneColors.Critical) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ArdttButton(
                    text = "Отложить",
                    variant = ArdttButtonVariant.Outlined,
                    size = ArdttButtonSize.Compact,
                    enabled = progress == null,
                    onClick = { scope.launch { lite.postponeUpdate(rel.version, System.currentTimeMillis() + POSTPONE_MS) } },
                    modifier = Modifier.weight(1f),
                )
                ArdttButton(
                    text = if (progress != null) "Загрузка…" else "Обновить",
                    size = ArdttButtonSize.Compact,
                    busy = progress != null,
                    enabled = progress == null,
                    onClick = {
                        if (!AppUpdate.canInstall(context)) {
                            error = "Разрешите OBS устанавливать приложения и нажмите «Обновить» ещё раз."
                            AppUpdate.openInstallPermission(context)
                            return@ArdttButton
                        }
                        scope.launch { install(rel) }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private const val POSTPONE_MS = 24 * 3600_000L
