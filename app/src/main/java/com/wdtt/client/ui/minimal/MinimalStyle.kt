package com.wdtt.client.ui.minimal

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 2.2.71: минималистичный стиль (светло-серый фон, карточки, чёрные «пилюли»,
 * один оранжевый акцент, подписи моноширинным капсом). Только оформление: действия
 * экранов передаются снаружи и остаются прежними.
 */
object Mini {
    data class Palette(
        val bg: Color,
        val card: Color,
        val ink: Color,
        val onInk: Color,
        val muted: Color,
        val line: Color,
        val track: Color,
        val accent: Color,
        val ok: Color,
        /** Контур плиток и кнопок, чтобы не сливались с фоном. */
        val edge: Color,
    )

    private val Light = Palette(
        bg = Color(0xFFF1F0EE), card = Color(0xFFFAFAF9), ink = Color(0xFF151515), onInk = Color.White,
        muted = Color(0xFF8B8984), line = Color(0xFFDCDAD6), track = Color(0xFFE7E5E1),
        accent = Color(0xFFEC5A35), ok = Color(0xFF2E9E5B), edge = Color(0xFFB7B4AE),
    )
    private val Dark = Palette(
        bg = Color(0xFF111111), card = Color(0xFF222221), ink = Color(0xFFF2F1EE), onInk = Color(0xFF111111),
        muted = Color(0xFF8F8D88), line = Color(0xFF3A3936), track = Color(0xFF2B2A28),
        accent = Color(0xFFF26A44), ok = Color(0xFF4CC27C), edge = Color(0xFF6A6863),
    )

    @Composable
    fun palette(): Palette = if (com.wdtt.client.ui.theme.isDarkSurface()) Dark else Light

    val CardShape = RoundedCornerShape(20.dp)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean = false,
    padding: Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = Mini.palette()
    var m = modifier.clip(Mini.CardShape).background(p.card)
    m = m.border(if (selected) 2.dp else 1.5.dp, if (selected) p.ink else p.edge, Mini.CardShape)
    if (onClick != null || onLongClick != null) {
        m = m.combinedClickable(role = Role.Button, onClick = { onClick?.invoke() }, onLongClick = onLongClick)
    }
    Column(m.padding(padding), content = content)
}

@Composable
fun MLabel(text: String, modifier: Modifier = Modifier, color: Color = Mini.palette().muted) {
    Text(
        text.uppercase(),
        modifier = modifier,
        color = color,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        letterSpacing = 1.4.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun MBig(value: String, unit: String = "", color: Color = Mini.palette().ink, size: androidx.compose.ui.unit.TextUnit = 36.sp) {
    Row(verticalAlignment = Alignment.Bottom) {
        // Без сильного сжатия букв: на телефонах цифры налезали друг на друга.
        Text(
            value, color = color, fontSize = size, lineHeight = size * 1.15f, fontWeight = FontWeight.Bold,
            letterSpacing = (-0.5).sp, maxLines = 1, softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        if (unit.isNotBlank()) {
            Text(unit, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 4.dp, bottom = 7.dp))
        }
    }
}

enum class PillStyle { Dark, Light, Accent }

@Composable
fun MPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Dark,
    enabled: Boolean = true,
) {
    val p = Mini.palette()
    val bgTarget = when (style) {
        PillStyle.Dark -> p.ink
        PillStyle.Light -> p.track
        PillStyle.Accent -> p.accent
    }
    val bg by animateColorAsState(if (enabled) bgTarget else p.track, tween(250), label = "pill")
    val fg = when {
        !enabled -> p.muted
        style == PillStyle.Light -> p.ink
        style == PillStyle.Accent -> Color.White
        else -> p.onInk
    }
    Box(
        modifier
            .height(40.dp)
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp))
    }
}

/** Сегменты в «капсуле»: выбранный — чёрный. [enabled]=false — серый и не нажимается. */
@Composable
fun MSegment(
    options: List<Pair<String, String>>,
    selected: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val p = Mini.palette()
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(p.track)
            .border(1.5.dp, p.edge, RoundedCornerShape(50)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { (key, title) ->
            val on = key == selected
            val bg by animateColorAsState(if (on && enabled) p.ink else if (on) p.muted else Color.Transparent, tween(220), label = "seg")
            Box(
                Modifier
                    .weight(1f)
                    .height(34.dp)
                    .clip(RoundedCornerShape(50))
                    .background(bg)
                    .clickable(enabled = enabled, role = Role.RadioButton) { onSelect(key) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    color = if (on) p.onInk else if (enabled) p.muted else p.muted.copy(alpha = 0.5f),
                )
            }
        }
    }
}

/** Столбики: последние значения, последний — оранжевый. Значения 0..1. */
@Composable
fun MBars(values: List<Float>, modifier: Modifier = Modifier, slots: Int = 7) {
    val p = Mini.palette()
    val shown = values.takeLast(slots)
    Row(modifier.height(58.dp), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.Bottom) {
        repeat(slots) { i ->
            val v = shown.getOrNull(i - (slots - shown.size))
            Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(5.dp)).background(p.track), contentAlignment = Alignment.BottomCenter) {
                if (v != null && v > 0f) {
                    val last = i == slots - 1
                    Box(
                        Modifier.fillMaxWidth().fillMaxHeight(v.coerceIn(0.08f, 1f)).clip(RoundedCornerShape(5.dp))
                            .background(if (last) p.accent else p.line),
                    )
                }
            }
        }
    }
}

/** Строка «подпись … значение» и тонкая полоска под ней. */
@Composable
fun MMeter(label: String, value: String, fraction: Float, accent: Boolean = false) {
    val p = Mini.palette()
    // 3.0.1: новое значение (процессор раз в 10 с) — плавный переход, без рывка полоски.
    val shown by androidx.compose.animation.core.animateFloatAsState(
        fraction.coerceIn(0f, 1f), androidx.compose.animation.core.tween(600), label = "meter",
    )
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = p.ink)
            Text(value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = if (accent) p.accent else p.ink)
        }
        Box(Modifier.padding(top = 4.dp, bottom = 8.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(p.track)) {
            Box(Modifier.fillMaxWidth(shown).height(3.dp).clip(RoundedCornerShape(2.dp)).background(if (accent) p.accent else p.ink))
        }
    }
}

@Composable
fun MChip(text: String, selected: Boolean = false, accent: Boolean = false, onClick: (() -> Unit)? = null) {
    val p = Mini.palette()
    val bg = when {
        accent -> p.accent
        selected -> p.ink
        else -> p.track
    }
    val fg = if (accent) Color.White else if (selected) p.onInk else p.ink
    var m = Modifier.clip(RoundedCornerShape(50)).background(bg)
    if (onClick != null) m = m.clickable(role = Role.Button, onClick = onClick)
    Text(text, color = fg, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = m.padding(horizontal = 11.dp, vertical = 5.dp))
}

/** Круглая кнопка с иконкой и подписью (быстрые действия на главной). */
@Composable
fun MQuickButton(icon: ImageVector, title: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val p = Mini.palette()
    Column(
        modifier.clip(RoundedCornerShape(18.dp)).background(p.card)
            .border(1.5.dp, p.edge, RoundedCornerShape(18.dp)).clickable(role = Role.Button, onClick = onClick).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(34.dp).border(1.5.dp, p.edge, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = p.ink, modifier = Modifier.size(17.dp))
        }
        Text(title, color = p.ink, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 5.dp), maxLines = 1)
    }
}

/** Нижняя панель: круглые иконки в «капсуле», выбранная — с тёмной обводкой. */
@Composable
fun MNavBar(
    items: List<com.wdtt.client.ui.components.layout.ArdttNavItem>,
    selectedRoute: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = Mini.palette()
    val haptics = com.wdtt.client.ui.motion.LocalAppHaptics.current
    val onSelectLatest = androidx.compose.runtime.rememberUpdatedState(onSelect)
    val selectedLatest = androidx.compose.runtime.rememberUpdatedState(selectedRoute)
    // Жидкое стекло — тем же переключателем, что и верхняя панель; null — выключено.
    val backdrop = com.wdtt.client.ui.components.surface.LocalGlassBackdrop.current
        ?.takeIf { com.wdtt.client.ui.components.surface.LiquidGlass.supported }
    val bar: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                .background(if (backdrop == null) p.card else Color.Transparent)
                .border(1.5.dp, p.edge, RoundedCornerShape(50))
                // 2.2.71: палец ведётся по панели — вкладка под ним открывается на ходу, как свайп экранов.
                .pointerInput(items.map { it.route }) {
                    var last: String? = null
                    fun pick(x: Float) {
                        val i = (x / size.width * items.size).toInt().coerceIn(0, items.lastIndex)
                        val r = items[i].route
                        if (r != last) {
                            last = r
                            haptics.perform(com.wdtt.client.ui.motion.Haptic.Tick)
                            onSelectLatest.value(r)
                        }
                    }
                    detectHorizontalDragGestures(
                        onDragStart = { last = selectedLatest.value; pick(it.x) },
                        onDragEnd = { last = null },
                        onDragCancel = { last = null },
                    ) { change, _ -> change.consume(); pick(change.position.x) }
                }
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEach { item ->
                val on = item.route == selectedRoute
                val ring by animateColorAsState(if (on) p.ink else p.edge, tween(220), label = "nav")
                Box(
                    Modifier.size(48.dp).clip(CircleShape).border(if (on) 2.4.dp else 1.5.dp, ring, CircleShape)
                        .clickable(role = Role.Tab) {
                            if (!on) haptics.perform(com.wdtt.client.ui.motion.Haptic.Click)
                            onSelect(item.route)
                        }
                        .semantics { contentDescription = item.label },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(item.icon, contentDescription = null, tint = if (on) p.ink else p.muted, modifier = Modifier.size(21.dp))
                    if (item.dot || item.badgeCount > 0) {
                        Box(Modifier.align(Alignment.TopEnd).padding(7.dp).size(8.dp).background(p.accent, CircleShape))
                    }
                }
            }
        }
    }
    Box(
        modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        val width = Modifier.widthIn(max = 420.dp).fillMaxWidth()
        if (backdrop == null) {
            Box(width) { bar() }
        } else {
            val dark = com.wdtt.client.ui.theme.isDarkSurface()
            com.wdtt.client.ui.components.surface.LiquidGlassPanel(
                backdrop = backdrop,
                cornerRadius = 32.dp,
                tint = p.card.copy(alpha = backdrop.veil(dark)),
                dark = dark,
                blur = backdrop.frost(),
                modifier = width,
            ) { bar() }
        }
    }
}
