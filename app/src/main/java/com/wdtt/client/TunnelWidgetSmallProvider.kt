package com.wdtt.client

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews

/**
 * Виджет 1×1 (2.2.1, идея из WDTT-Plus v6): одна кнопка, нажатие включает или
 * выключает туннель, цвет круга — состояние. Нажатие обрабатывает базовый
 * [TunnelWidgetProvider.onReceive]; [TunnelWidgetProvider.refresh] обновляет и этот виджет.
 */
class TunnelWidgetSmallProvider : TunnelWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        refreshSmall(context)
    }

    enum class State { OFF, CONNECTING, ON, PAUSED }

    companion object {
        fun state(running: Boolean, connecting: Boolean, paused: Boolean): State = when {
            paused -> State.PAUSED
            connecting -> State.CONNECTING
            running -> State.ON
            else -> State.OFF
        }

        /** Цвет круга: зелёный — подключено, янтарный — подключение, синий — пауза, серый — выключено. */
        fun color(state: State): Int = when (state) {
            State.ON -> Color.parseColor("#22C55E")
            State.CONNECTING -> Color.parseColor("#F59E0B")
            State.PAUSED -> Color.parseColor("#3B82F6")
            State.OFF -> Color.parseColor("#6B7280")
        }

        fun refreshSmall(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app)
            val ids = manager.getAppWidgetIds(ComponentName(app, TunnelWidgetSmallProvider::class.java))
            if (ids.isEmpty()) return
            val st = state(
                running = TunnelManager.running.value,
                connecting = TunnelManager.isConnecting.value || TunnelManager.isReconnecting.value,
                paused = TunnelManager.trustedPause.value != null,
            )
            val views = RemoteViews(app.packageName, R.layout.tunnel_widget_small)
            views.setInt(R.id.widget_small_circle, "setColorFilter", color(st))
            views.setInt(R.id.widget_small_icon, "setColorFilter", Color.WHITE)
            views.setContentDescription(
                R.id.widget_small_icon,
                when (st) {
                    State.OFF -> "Подключиться"
                    State.CONNECTING -> "Подключение… Нажмите, чтобы отменить"
                    State.PAUSED -> "Пауза в доверенной сети. Нажмите, чтобы отключить"
                    State.ON -> "Подключено. Нажмите, чтобы отключить"
                },
            )
            val toggle = PendingIntent.getBroadcast(
                app, 2,
                Intent(app, TunnelWidgetSmallProvider::class.java).setAction(ACTION_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_small_root, toggle)
            ids.forEach { manager.updateAppWidget(it, views) }
        }
    }
}
