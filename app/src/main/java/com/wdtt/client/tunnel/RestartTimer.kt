package com.wdtt.client

import android.content.Context
import com.wdtt.client.lite.LiteSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 3.0.8: переподключение каждые N часов, пока туннель включён. Один на процесс. */
internal object RestartTimer {
    private var job: Job? = null

    @Synchronized
    fun start(context: Context) {
        if (job?.isActive == true) return
        val appContext = context.applicationContext
        job = TunnelManager.scope.launch {
            combine(TunnelManager.running, LiteSettings(appContext).restartHours) { on, hours -> if (on) hours else 0 }
                .distinctUntilChanged()
                .collectLatest { hours ->
                    if (hours <= 0) return@collectLatest
                    delay(hours * 3_600_000L)
                    com.wdtt.client.lite.RawLog.add("[ТАЙМЕР] Переподключение: прошло $hours ч")
                    TunnelControl.restart(appContext)
                }
        }
    }
}
