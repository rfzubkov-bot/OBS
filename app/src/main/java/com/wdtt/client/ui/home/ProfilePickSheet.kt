package com.wdtt.client.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.lite.CountryFlag
import com.wdtt.client.ui.components.control.ArdttButton
import com.wdtt.client.ui.components.control.ArdttButtonVariant
import com.wdtt.client.ui.components.surface.ArdttBottomSheet

/** Выбор профиля на главном экране: нажатие сразу делает профиль активным. */
@Composable
internal fun ProfilePickSheet(
    profiles: List<ConnectionProfile>,
    activeId: String,
    onPick: (ConnectionProfile) -> Unit,
    onDetails: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    ArdttBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.padding(horizontal = 20.dp)) {
        Text("Выбор профиля", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        profiles.forEach { p ->
            val active = p.id == activeId
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (active) scheme.primaryContainer else scheme.surfaceVariant)
                    .selectable(selected = active, role = Role.RadioButton) { onPick(p) }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    CountryFlag.withFlag(p.name.ifBlank { "Профиль" }),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
                    color = if (active) scheme.onPrimaryContainer else scheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (active) Icon(Icons.Rounded.Check, contentDescription = null, tint = scheme.onPrimaryContainer)
            }
        }
        ArdttButton(text = "Сведения о профиле", variant = ArdttButtonVariant.Tonal, onClick = onDetails, modifier = Modifier.fillMaxWidth())
    }
}
