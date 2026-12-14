package com.wdtt.client.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wdtt.client.lite.AppUpdate
import com.wdtt.client.lite.SiteCheck
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.surface.ArdttBottomSheet
import kotlinx.coroutines.launch

/** «Проверка сайтов»: открывается ли сайт напрямую и через туннель, и почему нет (2.2.13). */
@Composable
fun SiteCheckSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    var rows by remember { mutableStateOf<List<SiteCheck.Row>?>(null) }
    var running by remember { mutableStateOf(false) }
    fun start() {
        if (running) return
        running = true
        rows = null
        scope.launch {
            val tunnelUp = AppUpdate.tunnelReady && com.wdtt.client.TunnelManager.running.value
            rows = SiteCheck.run(context.applicationContext, tunnelUp)
            running = false
        }
    }
    LaunchedEffect(Unit) { start() }
    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp)) {
        Text("Проверка сайтов", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        val list = rows
        if (list == null) {
            Text("Проверяю напрямую и через туннель…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        } else {
            list.forEach { r ->
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text(r.site.name, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                    r.direct?.let { o ->
                        Text("Напрямую: ${SiteCheck.words(o)}", style = MaterialTheme.typography.bodySmall,
                            color = if (o.ok) scheme.onSurfaceVariant else WhitelistOrange)
                    }
                    r.tunnel?.let { o ->
                        Text("Через туннель: ${SiteCheck.words(o)}", style = MaterialTheme.typography.bodySmall,
                            color = if (o.ok) scheme.onSurfaceVariant else scheme.error)
                    }
                }
            }
            if (list.none { it.tunnel != null }) {
                Text("Туннель не подключён — проверено только напрямую.", style = MaterialTheme.typography.bodySmall, color = scheme.outline)
            }
            ArdttButton(
                text = "Проверить ещё раз",
                variant = ArdttButtonVariant.Tonal,
                onClick = { start() },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
    }
}
