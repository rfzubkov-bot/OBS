package com.wdtt.client

import android.app.Application
import android.content.Context
import com.wireguard.android.backend.GoBackend

class WdttApplication : Application() {
    @Volatile
    private var backendInstance: GoBackend? = null

    val backend: GoBackend
        get() = getBackend(this)

    override fun onCreate() {
        super.onCreate()
        com.wdtt.client.lite.CrashLog.install(this)
        // The crash report process needs nothing else from the app.
        if (com.wdtt.client.lite.CrashLog.isCrashProcess(this)) return
        com.wdtt.client.servers.SshDeployer.attach(this) // ключи серверов SSH и журнал установки
        com.wdtt.client.lite.RawLog.init(this)
        com.wdtt.client.lite.ExitReasons.logSinceLastStart(this)
        NotificationHelper.ensureTunnelChannel(this)
        AppShortcuts.refreshAsync(this)
        com.wdtt.client.lite.ExpiryWarningWorker.schedule(this)
        com.wdtt.client.lite.DailyReportWorker.schedule(this)
        com.wdtt.client.lite.ServerWatchWorker.schedule(this)
        com.wdtt.client.lite.AppUpdateWorker.schedule(this)
        com.wdtt.client.lite.SubscriptionWorker.schedule(this)
        com.wdtt.client.lite.AutoSwitch.start(this)
        com.wdtt.client.lite.UptimeLog.follow(this, TunnelManager.scope)
        com.wdtt.client.lite.Incidents.follow(this, TunnelManager.scope)
    }

    fun getBackend(context: Context): GoBackend {
        return backendInstance ?: synchronized(this) {
            backendInstance ?: GoBackend(context.applicationContext).also { backendInstance = it }
        }
    }
}
