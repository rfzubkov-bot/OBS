package com.wdtt.client.ui.components.layout

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset

/** Plain background behind every screen; [arc] adds the teal corner circle of the home screen. */
@Composable
fun ArdttBackdrop(modifier: Modifier = Modifier, arc: Boolean = false) {
    val accent = MaterialTheme.colorScheme.primary
    Box(
        modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).drawBehind {
            // Sits above the connect button, so the button keeps its contrast.
            if (arc) drawCircle(accent, radius = size.width, center = Offset(0f, -size.width * 0.35f))
        },
    )
}
