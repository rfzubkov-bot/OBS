package com.wdtt.client.lite

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.flow.first

/** 2.2.29: мощность «Авто» — уровень по заряду, зарядке и типу сети. */
object AutoPower {
    private const val LOW_BATTERY = 20

    fun level(charging: Boolean, wifi: Boolean, percent: Int, powerSave: Boolean): PowerLevel = when {
        !charging && (powerSave || percent in 0..LOW_BATTERY) -> PowerLevel.Stable
        charging && wifi -> PowerLevel.Maximum
        else -> PowerLevel.Balanced
    }

    fun current(context: Context): PowerLevel {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val raw = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val cm = context.getSystemService(ConnectivityManager::class.java)
        // Активной сетью при включённом туннеле бывает сам VPN, поэтому смотрим все сети.
        @Suppress("DEPRECATION")
        val wifi = cm?.allNetworks.orEmpty().any {
            val caps = cm?.getNetworkCapabilities(it)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        return level(
            charging = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
            wifi = wifi,
            percent = if (raw >= 0 && scale > 0) raw * 100 / scale else -1,
            powerSave = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true,
        )
    }

    /**
     * Если «Авто» включено, записывает подходящий уровень. [reconnect] false — потоки
     * всё равно сейчас перезапустятся, отдельный перезапуск не нужен.
     */
    suspend fun apply(context: Context, reconnect: Boolean = true) {
        val lite = LiteSettings(context)
        if (!lite.powerAuto.first()) return
        val level = current(context)
        if (level == lite.powerLevel.first()) return
        RawLog.add("[POWER] авто: ${level.title}")
        lite.savePowerLevel(level)
        SettingsStore(context).saveWorkersPerHash(level.workers)
        if (reconnect) TunnelManager.changeWorkers(level.workers) else TunnelManager.presetWorkers(level.workers)
    }
}
