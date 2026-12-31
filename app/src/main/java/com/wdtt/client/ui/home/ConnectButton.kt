package com.wdtt.client.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class TunnelUiState { Off, Connecting, On }

/** Барашек рисуется в квадрате 320×320. */
private const val VIEW = 320f

private val Gold = Color(0xFFF2B63D)
private val Ink = Color(0xFF2F1218)
private val Skin = Color(0xFFF8D5B8)
private val Ear = Color(0xFFE5B48F)

private fun path(d: String): Path = PathParser().parsePathString(d).toPath()

private class LambPaths {
    val hornLeft = path("M114 128C78 112 66 156 92 166C114 172 118 142 98 142")
    val hornRight = path("M206 128C242 112 254 156 228 166C206 172 202 142 222 142")
    val hat = path("M122 100Q132 46 160 34Q188 46 198 100Z")
    val hatLines = path("M160 36V100M140 62L133 98M180 62L187 98")
    val hatBand = path("M114 98Q160 112 206 98L198 118Q160 128 122 118Z")
    val tassel = path("M160 36Q178 28 182 46")
    val tasselEnd = path("M177 44h10l3 18h-16z")
    val sadBrows = path("M128 138l18-7M192 138l-18-7")
    val sadMouth = path("M146 188Q160 176 174 188")
    val tear = path("M184 160q-8 12 0 14q8-2 0-14z")
    val happyEyes = path("M128 151Q138 138 148 151M172 151Q182 138 192 151")
    val happyMouth = path("M140 176Q160 204 180 176Z")
    val nose = path("M152 163h16l-8 9z")
    val scarf = path("M114 196Q160 226 206 196L210 212Q160 242 110 212Z")
    val scarfEnd = path("M180 218l22-6l10 46l-22 5z")
}

/**
 * 3.0.7: кнопка подключения — барашек. Выключен — грустный на сером круге, подключается —
 * покачивается на оранжевом, подключён — улыбается и подпрыгивает на красном.
 * Выключенная кнопка не перерисовывается на каждом кадре.
 */
@Composable
fun ConnectButton(
    state: TunnelUiState,
    blend: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Real connection stages; null — the client does not report them. */
    stages: com.wdtt.client.lite.StageView? = null,
) {
    val on = state == TunnelUiState.On
    val connecting = state == TunnelUiState.Connecting
    val moving = state != TunnelUiState.Off && rememberMotionScale() >= 1f
    val paths = remember { LambPaths() }
    // Фазы читаются только при рисовании: пересборки экрана на каждом кадре нет.
    val still = remember { mutableFloatStateOf(0f) }
    var hop: State<Float> = still
    var sway: State<Float> = still
    var spin: State<Float> = still
    if (moving) {
        val t = rememberInfiniteTransition(label = "lamb")
        hop = t.animateFloat(0f, 1f, infiniteRepeatable(tween(450), RepeatMode.Reverse), label = "hop")
        sway = t.animateFloat(-1f, 1f, infiniteRepeatable(tween(300), RepeatMode.Reverse), label = "sway")
        spin = t.animateFloat(0f, 360f, infiniteRepeatable(tween(14_000, easing = LinearEasing)), label = "spin")
    }
    val disc by animateColorAsState(
        when (state) {
            TunnelUiState.Off -> Color(0xFF8D8580)
            TunnelUiState.Connecting -> Color(0xFFD9662F)
            TunnelUiState.On -> Color(0xFFC0161F)
        },
        tween(600), label = "disc",
    )
    val stageFill by animateFloatAsState(
        targetValue = stages?.let { (if (it.failed) it.index + 1f else it.index.toFloat()) / it.total.coerceAtLeast(1) } ?: 0f,
        animationSpec = tween(650), label = "stageFill",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(
        if (pressed) 0.93f else 1f,
        spring(dampingRatio = 0.45f, stiffness = 600f), label = "press",
    )
    val label = when (state) {
        TunnelUiState.Off -> "Подключиться"
        TunnelUiState.Connecting -> "Подключение"
        TunnelUiState.On -> "Отключиться"
    }
    Box(
        modifier
            .size(236.dp)
            .scale(press)
            .clickable(interactionSource = interaction, indication = null, onClickLabel = label, onClick = onClick),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            scale(size.minDimension / VIEW, pivot = Offset.Zero) {
                val c = Offset(160f, 160f)
                if (on) rotate(spin.value, c) {
                    drawCircle(Gold, 148f, c, style = Stroke(6f, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 32.75f))))
                }
                drawCircle(disc, 132f, c)
                drawCircle(Gold, 132f, c, style = Stroke(5f))
                if (stageFill > 0f && !on) {
                    drawArc(
                        if (stages?.failed == true) Color(0xFFD32F2F) else Color.White,
                        -90f, 360f * stageFill, useCenter = false,
                        topLeft = Offset(16f, 16f), size = Size(288f, 288f), style = Stroke(9f, cap = StrokeCap.Round),
                    )
                }
                if (connecting) {
                    rotate(3f * sway.value, Offset(160f, 250f)) { lamb(paths, state, 0f) }
                } else {
                    translate(top = if (on) -10f * hop.value else 0f) { lamb(paths, state, if (on) 3f * sway.value else 0f) }
                }
            }
        }
        Text(
            label,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .background(MaterialTheme.colorScheme.surface, CircleShape)
                .padding(horizontal = 8.dp, vertical = 1.dp),
        )
    }
}

private fun DrawScope.lamb(p: LambPaths, state: TunnelUiState, tasselAngle: Float) {
    val off = state == TunnelUiState.Off
    val on = state == TunnelUiState.On
    val wool = if (on) Color(0xFFFFF8EC) else Color(0xFFEEE9E2)
    fun dot(color: Color, x: Float, y: Float, r: Float) = drawCircle(color, r, Offset(x, y))
    fun oval(color: Color, cx: Float, cy: Float, rx: Float, ry: Float, angle: Float = 0f) =
        rotate(angle, Offset(cx, cy)) { drawOval(color, Offset(cx - rx, cy - ry), Size(rx * 2, ry * 2)) }
    fun line(shape: Path, color: Color, width: Float) = drawPath(shape, color, style = Stroke(width, cap = StrokeCap.Round))

    for (x in floatArrayOf(122f, 180f)) drawRoundRect(Ink, Offset(x, 238f), Size(18f, 38f), CornerRadius(8f))
    listOf(
        Triple(105f, 205f, 32f), Triple(215f, 205f, 32f), Triple(125f, 235f, 30f), Triple(160f, 242f, 32f),
        Triple(195f, 235f, 30f), Triple(110f, 175f, 24f), Triple(210f, 175f, 24f),
    ).forEach { (x, y, r) -> dot(wool, x, y, r) }
    oval(wool, 160f, 205f, 60f, 42f)
    // Уши: у грустного опущены.
    oval(Ear, 94f, if (off) 178f else 162f, 24f, 10f, if (off) -35f else 10f)
    oval(Ear, 226f, if (off) 178f else 162f, 24f, 10f, if (off) 35f else -10f)
    drawRoundRect(Skin, Offset(112f, 108f), Size(96f, 100f), CornerRadius(46f))
    val horn = if (on) Gold else Color(0xFFB9A27A)
    line(p.hornLeft, horn, 12f)
    line(p.hornRight, horn, 12f)
    listOf(Triple(128f, 116f, 15f), Triple(149f, 110f, 17f), Triple(172f, 110f, 17f), Triple(193f, 116f, 15f))
        .forEach { (x, y, r) -> dot(wool, x, y, r) }
    drawPath(p.hat, Color.White)
    line(p.hatLines, Ink, 3f)
    drawPath(p.hatBand, Ink)
    rotate(tasselAngle, Offset(160f, 36f)) {
        line(p.tassel, Ink, 3f)
        drawPath(p.tasselEnd, Ink)
    }
    when (state) {
        TunnelUiState.Off -> {
            line(p.sadBrows, Ink, 4f)
            oval(Ink, 138f, 150f, 5f, 6f)
            oval(Ink, 182f, 150f, 5f, 6f)
            line(p.sadMouth, Ink, 4f)
            drawPath(p.tear, Color(0xFF6DB7F0))
        }
        TunnelUiState.Connecting -> {
            oval(Ink, 138f, 148f, 6f, 8f)
            oval(Ink, 182f, 148f, 6f, 8f)
            oval(Ink, 160f, 184f, 6f, 5f)
        }
        TunnelUiState.On -> {
            line(p.happyEyes, Ink, 5f)
            drawPath(p.happyMouth, Color(0xFF7D1220))
            line(p.happyMouth, Ink, 4f)
            oval(Color(0xBFF08A80), 128f, 170f, 11f, 7f)
            oval(Color(0xBFF08A80), 192f, 170f, 11f, 7f)
        }
    }
    drawPath(p.nose, Ink)
    drawPath(p.scarf, Color(0xFFB5121B))
    drawPath(p.scarfEnd, Color(0xFF7D0C18))
}
