package com.wdtt.client.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

/**
 * Semantic colors that Material's [ColorScheme] has no slot for.
 *
 * Anything role-based (surfaces, outlines, error) must come from
 * `MaterialTheme.colorScheme`; only product meanings live here.
 */
object ArdttColors {
    /** Chip / pill fill. Dark enough for white [onConnected] labels. Not status text. */
    val Connected = Color(0xFF4F6B12)

    /** Chip / pill fill for degraded state. White [onWarning] labels only. */
    val Warning = Color(0xFFB35C00)

    val OnConnected = Color(0xFFFFFFFF)
    val OnWarning = Color(0xFFFFFFFF)

    /** Status *text* on a light surface (≥ 4.5:1 on FAFCFF / E8EFF8). */
    val ConnectedOnLight = Color(0xFF4F6B12)
    val WarningOnLight = Color(0xFF9A4500)

    /** Status *text* on a dark surface (≥ 4.5:1 on 0F1722 / 233141). */
    val ConnectedOnDark = Color(0xFFB8E05A)
    val WarningOnDark = Color(0xFFF2B53A)

    fun connectedForeground(dark: Boolean): Color = if (dark) ConnectedOnDark else ConnectedOnLight

    fun warningForeground(dark: Boolean): Color = if (dark) WarningOnDark else WarningOnLight

    /**
     * Lit ring of the round power control on the illustrated tunnel screen.
     * Brighter than [Connected]: it sits on translucent shell over a photo,
     * not on a card, and is never used as text.
     */
    val SessionLit = Color(0xFFB8E05A)

    /** Telemetry recording frame and card contour. Bright so it reads on dark chrome. */
    val Recording = Color(0xFFFF3B30)

    /** Direct path accent (AmneziaWG over UDP). */
    val PathDirect = Color(0xFF2E7D32)

    /** Bypass path accent (RAW Dial via TURN). */
    val PathBypass = Color(0xFF1565C0)

    /** Warm support-card surface in the light theme. */
    val SupportSurface = Color(0xFFFFFBE6)

    /** Support-card accent on [SupportSurface]. */
    val SupportAccent = Color(0xFFB8860B)

    /** Readable support-card foreground on [SupportSurface]. */
    val SupportForeground = Color(0xFF7A5900)

    /** Cyan atmospheric glow behind illustrated tunnel drones. */
    val DroneGlow = Color(0xFF66D8FF)

    /** Neutral overlays that keep illustrated wallpaper text readable by time of day. */
    val WallpaperNightOverlay = Color(0xFF0F0E13)
    val WallpaperEveningOverlay = Color(0xFF1A120C)
    val WallpaperDayOverlay = Color(0xFFF7F5F0)

    val TerminalBg = Color(0xFF1A1A2E)
    val TerminalBgDark = Color(0xFF0D0D1A)
    val TerminalText = Color(0xFFE0E0E0)
    val TerminalGreen = Color(0xFF4CAF50)
    val TerminalBlue = Color(0xFF42A5F5)
    val TerminalRed = Color(0xFFEF5350)
    val TerminalCounter = Color(0xFF1E88E5)
}

/** Light — neutral greys with an olive accent (2.2.23 style). */
val ArdttLightColorScheme = lightColorScheme(
    primary = Color(0xFF4F6B12),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDDEFB5),
    onPrimaryContainer = Color(0xFF1B2605),
    secondary = Color(0xFF5B6357),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE6EAE1),
    onSecondaryContainer = Color(0xFF1F241D),
    tertiary = Color(0xFF8A5A00),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFE3B0),
    onTertiaryContainer = Color(0xFF2C1C00),
    background = Color(0xFFF4F6F1),
    onBackground = Color(0xFF161816),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF161816),
    surfaceVariant = Color(0xFFEBEEE7),
    onSurfaceVariant = Color(0xFF4E564B),
    outline = Color(0xFF7A8276),
    outlineVariant = Color(0xFFDCE0D7),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    inverseSurface = Color(0xFF161816),
    inverseOnSurface = Color(0xFFF2F4EF),
    inversePrimary = Color(0xFFB8E05A),
    surfaceTint = Color(0xFF4F6B12),
    surfaceDim = Color(0xFFE2E5DE),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F9F5),
    surfaceContainer = Color(0xFFF1F3EE),
    surfaceContainerHigh = Color(0xFFEBEEE7),
    surfaceContainerHighest = Color(0xFFE4E8E0),
)

/** Dark — near-black greys with a lime accent and amber support (2.2.23 style). */
val ArdttDarkColorScheme = darkColorScheme(
    primary = Color(0xFFB8E05A),
    onPrimary = Color(0xFF10140A),
    primaryContainer = Color(0xFF2A3A12),
    onPrimaryContainer = Color(0xFFD9F0A8),
    secondary = Color(0xFFA3AB9F),
    onSecondary = Color(0xFF10140A),
    secondaryContainer = Color(0xFF1F231F),
    onSecondaryContainer = Color(0xFFE4E8E0),
    tertiary = Color(0xFFF2B53A),
    onTertiary = Color(0xFF1A1204),
    tertiaryContainer = Color(0xFF3A2C0E),
    onTertiaryContainer = Color(0xFFFFE0A3),
    background = Color(0xFF0E100E),
    onBackground = Color(0xFFF2F4EF),
    surface = Color(0xFF161816),
    onSurface = Color(0xFFF2F4EF),
    surfaceVariant = Color(0xFF1F231F),
    onSurfaceVariant = Color(0xFFA3AB9F),
    outline = Color(0xFF4A514A),
    outlineVariant = Color(0xFF262A26),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFF2F4EF),
    inverseOnSurface = Color(0xFF161816),
    inversePrimary = Color(0xFF4F6B12),
    surfaceTint = Color(0xFFB8E05A),
    surfaceDim = Color(0xFF0E100E),
    surfaceBright = Color(0xFF2A2E2A),
    surfaceContainerLowest = Color(0xFF0A0C0A),
    surfaceContainerLow = Color(0xFF121412),
    surfaceContainer = Color(0xFF161816),
    surfaceContainerHigh = Color(0xFF1B1E1B),
    surfaceContainerHighest = Color(0xFF222622),
)

/** Blend factors used when the illustrated wallpaper drives the palette. */
private object WallpaperBlend {
    fun primary(dark: Boolean) = if (dark) 0.62f else 0.68f
    fun secondary(dark: Boolean) = if (dark) 0.35f else 0.40f
    fun tertiary(dark: Boolean) = if (dark) 0.30f else 0.36f
    fun primaryContainer(dark: Boolean) = if (dark) 0.30f else 0.26f
    fun secondaryContainer(dark: Boolean) = if (dark) 0.22f else 0.24f
    fun tertiaryContainer(dark: Boolean) = if (dark) 0.20f else 0.22f
    fun surface(dark: Boolean) = if (dark) 0.22f else 0.18f
    fun surfaceVariant(dark: Boolean) = if (dark) 0.30f else 0.26f
    fun background(dark: Boolean) = if (dark) 0.18f else 0.14f
    fun outline(dark: Boolean) = if (dark) 0.16f else 0.14f
    fun outlineVariant(dark: Boolean) = if (dark) 0.22f else 0.18f
    const val SurfaceTint = 0.45f
}

/** Pull the wallpaper accent through every tinted role of [base]. */
fun wallpaperAdaptedColorScheme(
    base: ColorScheme,
    accent: Color,
    darkTheme: Boolean,
): ColorScheme {
    val primary = lerp(base.primary, accent, WallpaperBlend.primary(darkTheme))
    val secondary = lerp(base.secondary, accent, WallpaperBlend.secondary(darkTheme))
    val tertiary = lerp(base.tertiary, accent, WallpaperBlend.tertiary(darkTheme))
    val primaryContainer =
        lerp(base.primaryContainer, accent, WallpaperBlend.primaryContainer(darkTheme))
    val secondaryContainer =
        lerp(base.secondaryContainer, accent, WallpaperBlend.secondaryContainer(darkTheme))
    val tertiaryContainer =
        lerp(base.tertiaryContainer, accent, WallpaperBlend.tertiaryContainer(darkTheme))
    val surfaceTint = lerp(primary, accent, WallpaperBlend.SurfaceTint)
    val surface = lerp(base.surface, surfaceTint, WallpaperBlend.surface(darkTheme))
    val surfaceVariant =
        lerp(base.surfaceVariant, surfaceTint, WallpaperBlend.surfaceVariant(darkTheme))
    val background = lerp(base.background, surfaceTint, WallpaperBlend.background(darkTheme))
    val outline = lerp(base.outline, surfaceTint, WallpaperBlend.outline(darkTheme))
    val outlineVariant =
        lerp(base.outlineVariant, surfaceTint, WallpaperBlend.outlineVariant(darkTheme))
    return base.copy(
        primary = primary,
        onPrimary = ArdttSurface.contentColorOn(primary),
        primaryContainer = primaryContainer,
        onPrimaryContainer = ArdttSurface.contentColorOn(primaryContainer),
        secondary = secondary,
        onSecondary = ArdttSurface.contentColorOn(secondary),
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = ArdttSurface.contentColorOn(secondaryContainer),
        tertiary = tertiary,
        onTertiary = ArdttSurface.contentColorOn(tertiary),
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = ArdttSurface.contentColorOn(tertiaryContainer),
        surface = surface,
        onSurface = ArdttSurface.contentColorOn(surface),
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = ArdttSurface.mutedContentColorOn(surfaceVariant),
        background = background,
        onBackground = ArdttSurface.contentColorOn(background),
        outline = outline,
        outlineVariant = outlineVariant,
        surfaceTint = surfaceTint,
    )
}
