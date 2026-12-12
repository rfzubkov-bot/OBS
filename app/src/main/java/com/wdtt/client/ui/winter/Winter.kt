package com.wdtt.client.ui.winter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Winter mode: from 27 November to 10 January, while connected, snow falls over the
 * app and Ded Moroz flies across with his reindeer; the tunnel notification gets a
 * snowflake icon and a picture of the sleigh. The user can turn it off in settings.
 */
object Winter {
    private const val PREFS = "obs_winter"

    fun inSeason(now: Calendar = Calendar.getInstance()): Boolean {
        val m = now.get(Calendar.MONTH)
        val d = now.get(Calendar.DAY_OF_MONTH)
        return (m == Calendar.NOVEMBER && d >= 27) || m == Calendar.DECEMBER || (m == Calendar.JANUARY && d <= 10)
    }

    /** Switch state, observed by the UI. */
    val enabledState = mutableStateOf(true)

    fun load(context: Context) {
        enabledState.value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", true)
    }

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", on).apply()
        enabledState.value = on
    }

    fun active(context: Context): Boolean =
        inSeason() && context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", true)

    @Volatile private var sleighBitmap: Bitmap? = null

    /** The sleigh picture for the notification (large icon). */
    fun notificationPicture(): Bitmap = sleighBitmap ?: Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also { bmp ->
        val c = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF16324F.toInt() }
        c.drawCircle(128f, 128f, 128f, bg)
        val flake = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
        val rnd = Random(7)
        repeat(26) { c.drawCircle(rnd.nextFloat() * 256f, rnd.nextFloat() * 256f, 2f + rnd.nextFloat() * 3f, flake) }
        // Moon.
        c.drawCircle(196f, 62f, 26f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFF4C2.toInt() })
        c.save()
        c.translate(14f, 96f)
        c.scale(1.14f, 1.14f)
        drawSleigh(c, 0f)
        c.restore()
        sleighBitmap = bmp
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    /**
     * Ded Moroz in his sleigh with two reindeer, flying right. Drawn in a 200×80 box;
     * [phase] 0..1 moves the reindeer legs.
     */
    fun drawSleigh(c: Canvas, phase: Float) {
        val legSwing = sin(phase * 2 * PI).toFloat() * 5f
        fun fill(color: Long) = paint.apply { this.color = color.toInt(); style = Paint.Style.FILL }
        fun line(color: Long, w: Float) = stroke.apply { this.color = color.toInt(); strokeWidth = w }

        // Reins from the sleigh to the reindeer.
        c.drawLine(78f, 38f, 128f, 36f, line(0xFFB08040, 1.6f))
        c.drawLine(128f, 36f, 168f, 32f, line(0xFFB08040, 1.6f))

        // Two reindeer: the back one slightly lower.
        for ((i, x) in listOf(118f, 158f).withIndex()) {
            val y = if (i == 0) 40f else 34f
            val swing = if (i == 0) legSwing else -legSwing
            val legs = line(0xFF6B4423, 3f)
            c.drawLine(x - 12f, y + 4f, x - 16f + swing, y + 18f, legs)
            c.drawLine(x - 6f, y + 4f, x - 4f - swing, y + 18f, legs)
            c.drawLine(x + 8f, y + 4f, x + 12f + swing, y + 17f, legs)
            c.drawLine(x + 13f, y + 3f, x + 19f - swing, y + 15f, legs)
            c.drawOval(RectF(x - 18f, y - 6f, x + 16f, y + 8f), fill(0xFF8B5A2B))
            // Tail.
            c.drawCircle(x - 18f, y - 3f, 3f, fill(0xFFF3E6D0))
            // Neck and head.
            val neck = Path().apply { moveTo(x + 10f, y - 2f); lineTo(x + 20f, y - 16f); lineTo(x + 25f, y - 12f); lineTo(x + 16f, y + 2f); close() }
            c.drawPath(neck, fill(0xFF8B5A2B))
            c.drawOval(RectF(x + 18f, y - 21f, x + 32f, y - 12f), fill(0xFF8B5A2B))
            c.drawCircle(x + 32f, y - 16f, 2.2f, fill(0xFF3E2A1A))
            c.drawCircle(x + 25f, y - 18f, 1.2f, fill(0xFF1A1A1A))
            // Antlers.
            val a = line(0xFF5C3A1E, 1.8f)
            c.drawLine(x + 22f, y - 20f, x + 18f, y - 31f, a)
            c.drawLine(x + 19f, y - 27f, x + 13f, y - 30f, a)
            c.drawLine(x + 18f, y - 31f, x + 22f, y - 36f, a)
            c.drawLine(x + 25f, y - 20f, x + 27f, y - 31f, a)
            c.drawLine(x + 27f, y - 31f, x + 32f, y - 34f, a)
            // Harness.
            c.drawLine(x - 4f, y - 6f, x - 4f, y + 7f, line(0xFFD62828, 2.4f))
        }

        // Sleigh: runner and body.
        val runner = Path().apply {
            moveTo(10f, 64f); lineTo(80f, 64f)
            quadTo(94f, 64f, 92f, 52f)
        }
        c.drawPath(runner, line(0xFFC9A227, 3f))
        c.drawLine(28f, 56f, 28f, 64f, line(0xFFC9A227, 2.2f))
        c.drawLine(66f, 56f, 66f, 64f, line(0xFFC9A227, 2.2f))
        val body = Path().apply {
            moveTo(6f, 30f); lineTo(14f, 56f); lineTo(76f, 56f)
            quadTo(88f, 50f, 84f, 36f); lineTo(64f, 40f); lineTo(30f, 40f); lineTo(22f, 30f); close()
        }
        c.drawPath(body, fill(0xFFB71C1C))
        c.drawLine(14f, 50f, 78f, 50f, line(0xFFF2C14E, 2f))

        // Bag of presents behind him.
        c.drawOval(RectF(8f, 14f, 34f, 38f), fill(0xFF2E7D32))
        c.drawLine(18f, 15f, 24f, 9f, line(0xFF2E7D32, 3f))

        // Ded Moroz: blue coat with white fur, red cheeks, long beard, hat.
        c.drawRoundRect(RectF(34f, 12f, 58f, 42f), 8f, 8f, fill(0xFF1565C0))
        c.drawRect(RectF(34f, 34f, 58f, 38f), fill(0xFFFFFFFF))
        c.drawCircle(50f, 9f, 7.5f, fill(0xFFF5CBA7))
        c.drawCircle(54f, 10f, 1.8f, fill(0xFFE57373))
        val beard = Path().apply { moveTo(43f, 9f); quadTo(50f, 34f, 59f, 9f); quadTo(52f, 14f, 43f, 9f); close() }
        c.drawPath(beard, fill(0xFFFFFFFF))
        c.drawCircle(52f, 7f, 1f, fill(0xFF1A1A1A))
        val hat = Path().apply { moveTo(42f, 4f); quadTo(48f, -10f, 58f, 3f); close() }
        c.drawPath(hat, fill(0xFF1565C0))
        c.drawRect(RectF(41f, 2f, 59f, 5.5f), fill(0xFFFFFFFF))
        // Arm with the reins and a staff.
        c.drawLine(56f, 22f, 76f, 36f, line(0xFF1565C0, 5f))
        c.drawLine(38f, 30f, 32f, -6f, line(0xFFD9D9D9, 2.2f))
        c.drawCircle(32f, -7f, 3f, fill(0xFF90CAF9))
    }
}

private class Flake(var x: Float, var y: Float, val r: Float, val speed: Float, val drift: Float, val phase: Float)

/**
 * Snow over the whole app and the sleigh crossing the top every ~20 s. Draws only
 * while [visible]; nothing catches touches.
 */
@Composable
fun WinterOverlay(visible: Boolean, modifier: Modifier = Modifier) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(1200), label = "snow")
    if (alpha == 0f && !visible) return
    val flakes = remember {
        val rnd = Random(System.nanoTime())
        List(70) { Flake(rnd.nextFloat(), rnd.nextFloat(), 1.5f + rnd.nextFloat() * 3.5f, 0.04f + rnd.nextFloat() * 0.08f, rnd.nextFloat() * 0.02f, rnd.nextFloat() * 6.28f) }
    }
    var timeMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                val ms = now / 1_000_000
                val dt = if (last == 0L) 0f else ((ms - last).coerceAtMost(64)) / 1000f
                last = ms
                timeMs = ms
                for (f in flakes) {
                    f.y += f.speed * dt
                    f.x += sin(ms / 1000f + f.phase) * f.drift * dt
                    if (f.y > 1.02f) { f.y = -0.02f; f.x = Random.nextFloat() }
                    if (f.x < -0.02f) f.x = 1.02f
                    if (f.x > 1.02f) f.x = -0.02f
                }
            }
        }
    }
    Canvas(modifier) {
        val t = timeMs
        val w = size.width
        val h = size.height
        for (f in flakes) {
            drawCircle(Color.White.copy(alpha = 0.75f * alpha), radius = f.r * density / 1.6f, center = Offset(f.x * w, f.y * h))
        }
        // One flight takes 9 s, then a pause; the sleigh goes left to right with a bob.
        val cycle = 22_000L
        val flight = 9_000L
        val p = (t % cycle).toFloat() / flight
        if (p in 0f..1f) {
            val scale = (w / 200f) * 0.42f
            val sw = 220f * scale
            val x = -sw + p * (w + sw * 1.2f)
            val y = h * 0.16f + sin(p * PI.toFloat() * 3f) * 18f * density - p * h * 0.05f
            withTransform({
                translate(x, y)
                scale(scale, scale, Offset.Zero)
            }) {
                drawIntoCanvas { c ->
                    val nc = c.nativeCanvas
                    val save = nc.saveLayerAlpha(null, (255 * alpha).toInt())
                    Winter.drawSleigh(nc, (t % 600L) / 600f)
                    nc.restoreToCount(save)
                }
            }
            // A trail of sparkles behind the sleigh.
            for (k in 1..8) {
                val tx = x - k * 9f * density
                val ty = y + 42f * scale + sin((t / 120f) + k) * 4f * density
                drawCircle(Color(0xFFFFF59D).copy(alpha = (0.6f - k * 0.07f).coerceAtLeast(0f) * alpha), radius = (3.2f - k * 0.3f) * density, center = Offset(tx, ty))
            }
        }
    }
}
