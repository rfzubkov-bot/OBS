package com.wdtt.client

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.view.View
import android.widget.RemoteViews
import com.wdtt.client.lite.LiteSettings
import com.wdtt.client.lite.PowerLevel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Home screen widget in the app's style: a round button colored by power level
 * (neon rim at the maximum), the active profile, status with ping, and the level.
 * Tapping the button toggles the tunnel, tapping the text opens the app.
 */
open class TunnelWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        refresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_TOGGLE) return
        if (TunnelManager.sessionActive()) {
            TunnelControl.stop(context, "виджет")
            return
        }
        val needsVpnPermission = runCatching { VpnService.prepare(context) != null }.getOrDefault(true)
        if (needsVpnPermission) {
            // The system consent dialog needs an activity; it starts the tunnel when granted.
            runCatching {
                PendingIntent.getActivity(
                    context, 201,
                    Intent(context, VpnPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ).send()
            }
        } else {
            TunnelControl.startFromSavedSettings(context)
        }
    }

    companion object {
        const val ACTION_TOGGLE = "net.qwdttclient.app.ACTION_TOGGLE"

        private const val GRAPH_W = 480
        private const val GRAPH_H = 120

        /** График: скачивание — зелёная заливка с линией, загрузка — синяя линия. */
        private fun graphBitmap(down: LongArray, up: LongArray): android.graphics.Bitmap {
            val bmp = android.graphics.Bitmap.createBitmap(GRAPH_W, GRAPH_H, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            val maxV = maxOf(down.maxOrNull() ?: 0L, up.maxOrNull() ?: 0L, 50_000L).toFloat()
            val n = down.size
            val pad = 3f
            fun x(i: Int) = pad + (GRAPH_W - 2 * pad) * i / (n - 1).coerceAtLeast(1)
            fun y(v: Long) = GRAPH_H - pad - (GRAPH_H - 2 * pad) * (v / maxV)
            val grid = android.graphics.Paint().apply { color = Color.argb(40, 255, 255, 255); strokeWidth = 1f }
            c.drawLine(0f, GRAPH_H - pad, GRAPH_W.toFloat(), GRAPH_H - pad, grid)
            c.drawLine(0f, GRAPH_H / 2f, GRAPH_W.toFloat(), GRAPH_H / 2f, grid)
            val downLine = android.graphics.Path()
            val downFill = android.graphics.Path().apply { moveTo(x(0), GRAPH_H - pad) }
            for (i in 0 until n) {
                if (i == 0) downLine.moveTo(x(i), y(down[i])) else downLine.lineTo(x(i), y(down[i]))
                downFill.lineTo(x(i), y(down[i]))
            }
            downFill.lineTo(x(n - 1), GRAPH_H - pad); downFill.close()
            c.drawPath(downFill, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(70, 0x22, 0xC5, 0x5E); style = android.graphics.Paint.Style.FILL
            })
            val stroke = { col: Int -> android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = col; style = android.graphics.Paint.Style.STROKE; strokeWidth = 3f
                strokeJoin = android.graphics.Paint.Join.ROUND
            } }
            c.drawPath(downLine, stroke(Color.parseColor("#22C55E")))
            val upLine = android.graphics.Path()
            for (i in 0 until n) if (i == 0) upLine.moveTo(x(i), y(up[i])) else upLine.lineTo(x(i), y(up[i]))
            c.drawPath(upLine, stroke(Color.parseColor("#60A5FA")))
            return bmp
        }

        /** Kept for the tunnel service, which calls it on every state or stats change. */
        @Suppress("UNUSED_PARAMETER")
        fun updateWidgetState(context: Context, running: Boolean, statsText: String?) = refresh(context)

        /** Redraws every placed widget from the current tunnel state and settings. */
        fun refresh(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app)
            TunnelWidgetSmallProvider.refreshSmall(app)
            val ids = manager.getAppWidgetIds(ComponentName(app, TunnelWidgetProvider::class.java))
            if (ids.isEmpty()) return
            TunnelManager.scope.launch {
                val level = LiteSettings(app).powerLevel.first()
                val profileName = SettingsStore(app).currentProfileName.first()
                val views = render(app, level, profileName)
                ids.forEach { manager.updateAppWidget(it, views) }
            }
        }

        private fun render(context: Context, level: PowerLevel, profileName: String): RemoteViews {
            val running = TunnelManager.running.value
            val connecting = TunnelManager.isConnecting.value || TunnelManager.isReconnecting.value
            val on = running && !connecting
            val ping = if (on) TunnelManager.pingMs.value else 0L
            val views = RemoteViews(context.packageName, R.layout.tunnel_widget)

            val (bg, levelColor) = when (level) {
                PowerLevel.Stable -> (if (on) R.drawable.widget_btn_on_stable else R.drawable.widget_btn_off_stable) to R.color.widget_stable
                PowerLevel.Balanced -> (if (on) R.drawable.widget_btn_on_balanced else R.drawable.widget_btn_off_balanced) to R.color.widget_balanced
                PowerLevel.Maximum -> (if (on) R.drawable.widget_btn_on_max else R.drawable.widget_btn_off_max) to R.color.widget_max_text
            }
            val iconColor = when {
                level == PowerLevel.Maximum -> context.getColor(if (on) R.color.widget_night_text else R.color.widget_night_faint)
                on -> context.getColor(R.color.widget_on_level)
                else -> context.getColor(levelColor)
            }
            views.setImageViewResource(R.id.widget_button_bg, bg)
            views.setInt(R.id.widget_button_icon, "setColorFilter", iconColor)
            val trusted = TunnelManager.trustedPause.value
            views.setContentDescription(R.id.widget_button_icon, if (running || connecting || trusted != null) "Отключиться" else "Подключиться")

            views.setTextViewText(R.id.widget_title, com.wdtt.client.lite.CountryFlag.withFlag(profileName.ifBlank { "OBS" }))
            views.setTextViewText(
                R.id.widget_status,
                when {
                    connecting -> "Подключение…"
                    trusted != null -> "Пауза: доверенная сеть «$trusted»"
                    on && ping > 0 -> "Подключено · $ping мс"
                    on -> "Подключено"
                    else -> "Не подключено"
                },
            )
            val pingColor = when {
                ping <= 0 -> null
                ping < 100 -> Color.parseColor("#22C55E")
                ping < 200 -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#EF4444")
            }
            if (pingColor != null) {
                views.setViewVisibility(R.id.widget_ping_dot, View.VISIBLE)
                views.setInt(R.id.widget_ping_dot, "setColorFilter", pingColor)
            } else {
                views.setViewVisibility(R.id.widget_ping_dot, View.GONE)
            }
            views.setTextViewText(R.id.widget_level, level.title)
            views.setTextColor(R.id.widget_level, context.getColor(levelColor))
            val wifiNote = if (WhitelistProbe.onWifi) " (моб. сеть)" else ""
            when (if (on) WhitelistProbe.shown() else WhitelistProbe.Status.UNKNOWN) {
                WhitelistProbe.Status.WHITELIST -> {
                    views.setViewVisibility(R.id.widget_whitelist, View.VISIBLE)
                    views.setTextViewText(R.id.widget_whitelist, " · Белые списки$wifiNote: работают")
                    views.setTextColor(R.id.widget_whitelist, Color.parseColor("#F59E0B"))
                }
                WhitelistProbe.Status.OPEN -> {
                    views.setViewVisibility(R.id.widget_whitelist, View.VISIBLE)
                    views.setTextViewText(R.id.widget_whitelist, " · Белых списков нет$wifiNote")
                    views.setTextColor(R.id.widget_whitelist, context.getColor(R.color.widget_muted))
                }
                WhitelistProbe.Status.UNKNOWN -> views.setViewVisibility(R.id.widget_whitelist, View.GONE)
            }

            // Скорость и график (2.1.8) — только когда туннель работает.
            val (downHist, upHist) = com.wdtt.client.lite.TrafficMeter.history()
            if (on) {
                views.setViewVisibility(R.id.widget_speed_row, View.VISIBLE)
                views.setTextViewText(R.id.widget_down, "↓ " + com.wdtt.client.lite.TrafficMeter.format(com.wdtt.client.lite.TrafficMeter.downBps))
                views.setTextViewText(R.id.widget_up, "↑ " + com.wdtt.client.lite.TrafficMeter.format(com.wdtt.client.lite.TrafficMeter.upBps))
                if (downHist.size >= 2) {
                    views.setViewVisibility(R.id.widget_graph, View.VISIBLE)
                    views.setImageViewBitmap(R.id.widget_graph, graphBitmap(downHist, upHist))
                } else {
                    views.setViewVisibility(R.id.widget_graph, View.GONE)
                }
            } else {
                views.setViewVisibility(R.id.widget_speed_row, View.GONE)
                views.setViewVisibility(R.id.widget_graph, View.GONE)
            }

            val toggle = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, TunnelWidgetProvider::class.java).setAction(ACTION_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_toggle, toggle)
            val open = PendingIntent.getActivity(
                context, 1,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_info, open)
            return views
        }
    }
}
