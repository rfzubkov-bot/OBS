package com.wdtt.client.lite

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.flow.first

/** 2.2.33: мощность «Авто» — уровень по нагрузке; при низком заряде всегда «Стабильный». */
object AutoPower {
    private const val LOW_BATTERY = 20
    private const val HEAVY_BPS = 1_000_000L // байт/с: идёт скачивание
    private const val HEAVY_SAMPLES = 3      // замеры по 5 с подряд
    private const val QUIET_BPS = 50_000L    // ниже — покой
    private const val HOLD_MS = 60_000L      // вниз переключаемся не раньше, чем через минуту

    fun saving(charging: Boolean, percent: Int, powerSave: Boolean): Boolean =
        !charging && (powerSave || percent in 0..LOW_BATTERY)

    /** Вверх сразу, вниз после [HOLD_MS] без такой нагрузки. Начинает со «Сбалансированного». */
    class Load(start: Long) {
        private var lastHeavy = start - HOLD_MS
        private var lastBusy = start
        private var heavyInRow = 0

        fun level(now: Long, bps: Long, saving: Boolean): PowerLevel {
            // Короткий всплеск (открыли страницу) — не скачивание.
            heavyInRow = if (bps >= HEAVY_BPS) heavyInRow + 1 else 0
            if (heavyInRow >= HEAVY_SAMPLES || (heavyInRow > 0 && now - lastHeavy < HOLD_MS)) lastHeavy = now
            if (bps >= QUIET_BPS) lastBusy = now
            return when {
                saving -> PowerLevel.Stable
                now - lastHeavy < HOLD_MS -> PowerLevel.Maximum
                now - lastBusy < HOLD_MS -> PowerLevel.Balanced
                else -> PowerLevel.Stable
            }
        }
    }

    fun saving(context: Context): Boolean {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val raw = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        return saving(
            charging = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
            percent = if (raw >= 0 && scale > 0) raw * 100 / scale else -1,
            powerSave = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true,
        )
    }

    /** Сколько потоков запускать: в «Авто» все, лишние усыпляются по нагрузке. */
    suspend fun workers(lite: LiteSettings): Int =
        if (lite.powerAuto.first()) PowerLevel.Maximum.workers else lite.powerLevel.first().workers

    /**
     * В «Авто» клиент запускается со всеми потоками, лишние усыпляет
     * TunnelManager.startAutoWatch. [reconnect] false — потоки всё равно сейчас
     * перезапустятся, отдельный перезапуск не нужен.
     */
    suspend fun apply(context: Context, reconnect: Boolean = true) {
        val lite = LiteSettings(context)
        if (!lite.powerAuto.first()) return
        val workers = PowerLevel.Maximum.workers
        SettingsStore(context).saveWorkersPerHash(workers)
        if (reconnect) TunnelManager.changeWorkers(workers) else TunnelManager.presetWorkers(workers)
    }
}
