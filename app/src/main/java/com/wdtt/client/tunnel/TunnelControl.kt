package com.wdtt.client

import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import com.wdtt.client.lite.TunnelActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object TunnelControl {

    /**
     * [reason] — кто остановил туннель; пишется в журнал, чтобы отличать
     * отключение пользователем от остановки приложением или системой.
     */
    fun stop(context: Context, reason: String) {
        logStop(reason)
        val stopIntent = Intent(context, TunnelService::class.java).apply {
            action = "STOP"
            putExtra(EXTRA_STOP_LOGGED, true)
        }
        context.startService(stopIntent)
    }

    const val EXTRA_STOP_LOGGED = "stop_logged"

    /** Строка журнала об остановке — только если туннель работал или подключался. */
    fun logStop(reason: String) {
        // 2.2.21: отключился сам пользователь — сеанс закончен (время и трафик с нуля в следующий раз).
        TunnelManager.restarting = false
        if (com.wdtt.client.lite.SessionTracker.isUserStop(reason)) com.wdtt.client.lite.SessionTracker.end()
        else TunnelManager.noteDownReason(reason)
        if (!TunnelManager.running.value && !TunnelManager.isConnecting.value) return
        com.wdtt.client.lite.RawLog.add("[СТОП] Туннель остановлен: $reason")
        TunnelManager.lastStopReason = reason
    }

    /**
     * Every entry point (button, widget, quick settings tile, shortcut) starts here:
     * the active profile, RAW mode and the chosen power are applied first. Without
     * a profile or a VK call link the app opens instead of failing silently.
     */
    fun startFromSavedSettings(context: Context, prepared: Boolean = false) {
        val appContext = context.applicationContext
        // The service starts right away and prepares the profile itself. Android lets
        // a tile tap or the boot broadcast start a foreground service only for a few
        // seconds, and preparing may wait for the network (subscription refresh).
        val startIntent = Intent(appContext, TunnelService::class.java).apply {
            action = if (prepared) "START_SAVED" else TunnelService.ACTION_PREPARE_AND_START
        }
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(startIntent)
            else appContext.startService(startIntent)
        }
        if (started.isFailure) {
            android.util.Log.e("TunnelControl", "foreground start refused", started.exceptionOrNull())
            TunnelManager.scope.launch {
                withContext(Dispatchers.Main) {
                    TunnelManager.cancelConnectingIfNeeded()
                    Toast.makeText(appContext, "Android не дал запустить OBS в фоне. Откройте приложение.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * Disconnect and connect again with the saved settings (RAW switched, etc.).
     * Waits for the old tunnel to go down so the new one does not race it.
     */
    fun restart(context: Context) {
        com.wdtt.client.lite.AutoSwitch.grace()
        val appContext = context.applicationContext
        stop(appContext, "перезапуск с новыми настройками")
        TunnelManager.restarting = true
        TunnelManager.scope.launch {
            kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                TunnelManager.running.first { !it }
            }
            kotlinx.coroutines.delay(400)
            withContext(Dispatchers.Main) {
                TunnelManager.beginConnecting()
                startFromSavedSettings(appContext)
            }
        }
    }

    /**
     * 2.2.17: настройка сменилась (канал, профиль, транспорт, DNS, маскировка) — если туннель
     * работает или подключается, сразу переподключиться с ней, а не ждать следующего подключения.
     */
    fun applyNow(context: Context, what: String) {
        if (!TunnelManager.running.value && !TunnelManager.isConnecting.value) return
        com.wdtt.client.lite.RawLog.add("[КЛИЕНТ] $what — применяю сразу, переподключаюсь")
        restart(context)
    }

    /** Called by the service when the profile cannot connect. */
    internal fun reportProblem(appContext: Context, problem: TunnelActions.Problem) {
        Toast.makeText(appContext, TunnelActions.problemText(problem), Toast.LENGTH_LONG).show()
        runCatching {
            appContext.startActivity(Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        TunnelManager.cancelConnectingIfNeeded()
    }
}
