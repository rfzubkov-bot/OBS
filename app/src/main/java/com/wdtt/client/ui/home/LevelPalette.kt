package com.wdtt.client.ui.home

import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.wdtt.client.lite.PowerLevel

/**
 * Colors of the maximum level, flowing in this order. 2.2.3: red instead of the
 * rainbow neon — the connect button, the status light and the power card turn red
 * on «Максимум». [1] is the main accent.
 */
internal object Neon {
    val Light = listOf(Color(0xFFD32F2F), Color(0xFFE53935), Color(0xFFB71C1C), Color(0xFFFF5252))
    val Dark = listOf(Color(0xFFFF6B6B), Color(0xFFFF4D4D), Color(0xFFE53935), Color(0xFFFF8A80))
    val Night = Color(0xFF0C1020)
    val NightRaised = Color(0xFF151A30)
    val NightText = Color(0xFFF4F7FF)
    val NightMuted = Color(0xFFC7D0E6)
    val NightFaint = Color(0xFF8C97B8)
    val NightTrack = Color(0xFF262D4A)
}

internal data class LevelColors(
    val accent: Color,
    val onAccent: Color,
    val soft: Color,
    val neon: List<Color>,
)

@Composable
internal fun levelColors(level: PowerLevel): LevelColors {
    // 2.2.23: one accent for every level, the level is named in the capsules.
    val c = MaterialTheme.colorScheme
    return LevelColors(c.primary, c.onPrimary, c.primaryContainer, List(4) { c.primary })
}

/** Ping quality colors, shared by the home chip, the stats tile and the profile sheet. */
internal object PingColors {
    val Good = Color(0xFF22C55E)
    val Mid = Color(0xFFF59E0B)
    val Bad = Color(0xFFEF4444)
    fun of(ms: Long): Color? = when {
        ms <= 0 -> null
        ms < 100 -> Good
        ms < 200 -> Mid
        else -> Bad
    }
}

/**
 * Speed factor for decorative motion. With the system animation scale at 0
 * («Убрать анимацию») the colors still flow, only slower; one-shot effects are skipped.
 */
@Composable
internal fun rememberMotionScale(): Float {
    val context = LocalContext.current
    return remember {
        val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        if (scale == 0f) 0.4f else 1f
    }
}

@Composable
internal fun reducedMotion(): Boolean = rememberMotionScale() < 1f
