package com.wdtt.client.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import com.wdtt.client.ui.theme.isDarkSurface

/** Вершина: где по ширине, высота и полуширина основания (доли холста). */
private class Peak(val x: Float, val height: Float, val half: Float)

private val Far = listOf(Peak(0.08f, 0.84f, 0.42f), Peak(0.52f, 0.97f, 0.50f), Peak(0.93f, 0.87f, 0.42f))
private val Near = listOf(Peak(0.00f, 0.54f, 0.42f), Peak(0.30f, 0.66f, 0.40f), Peak(0.76f, 0.62f, 0.42f), Peak(1.04f, 0.48f, 0.36f))

/** 3.0.7: заснеженные горы позади барашка. Рисуются один раз, без анимации. */
@Composable
fun SnowMountains(modifier: Modifier = Modifier) {
    val dark = isDarkSurface()
    val far = if (dark) Color(0xFF2B3442) else Color(0xFFB9C6D8)
    val near = if (dark) Color(0xFF1E2530) else Color(0xFF8FA1BA)
    val snow = if (dark) Color(0xFFAEB9C9) else Color.White
    val path = remember { Path() }
    Canvas(modifier) {
        val w = size.width
        val base = size.height
        fun ridge(peaks: List<Peak>, color: Color) = peaks.forEach { p ->
            val top = Offset(p.x * w, base - p.height * base)
            val half = p.half * w
            path.reset()
            path.moveTo(top.x - half, base)
            path.lineTo(top.x, top.y)
            path.lineTo(top.x + half, base)
            path.close()
            // Подножие растворяется в фоне экрана.
            drawPath(path, Brush.verticalGradient(listOf(color, color.copy(alpha = 0f)), startY = top.y, endY = base))
            // Снежная шапка: верхняя треть склона с зубчатым краем.
            val dx = half * 0.28f
            val dy = (base - top.y) * 0.28f
            path.reset()
            path.moveTo(top.x, top.y)
            path.lineTo(top.x + dx, top.y + dy)
            path.lineTo(top.x + dx * 0.45f, top.y + dy * 0.75f)
            path.lineTo(top.x + dx * 0.1f, top.y + dy * 1.08f)
            path.lineTo(top.x - dx * 0.35f, top.y + dy * 0.78f)
            path.lineTo(top.x - dx, top.y + dy)
            path.close()
            drawPath(path, snow)
        }
        ridge(Far, far)
        ridge(Near, near)
    }
}
