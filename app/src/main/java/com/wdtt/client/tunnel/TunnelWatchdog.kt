package com.wdtt.client

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.wdtt.client.lite.RawLog

/**
 * Сторож туннеля. Ночью система может заморозить приложение: VPN на паузе из-за
 * пропавшей сети так и стоит, когда сеть уже вернулась (журнал 09.12: 25–106 минут).
 * Будильник, который срабатывает и в Doze, раз в ~15 минут будит службу, а она
 * проверяет, не пора ли поднять туннель. Заодно в журнал попадает, сколько
 * приложение было заморожено, и ограничения батареи, из-за которых это бывает.
 */
object TunnelWatchdog {
    const val ACTION = "WATCHDOG"
    private const val INTERVAL_MS = 15 * 60_000L
    private const val BATTERY_CHANNEL = "wdtt_battery"
    private const val BATTERY_NOTIFICATION_ID = 41
    private const val PREFS = "watchdog"
    private const val KEY_WARNED_AT = "battery_warned_at"

    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 7,
        Intent(context, TunnelWatchdogReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun schedule(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        // Неточный, но срабатывает и в Doze (в окнах обслуживания); точному нужно
        // отдельное разрешение, которого на Android 13+ по умолчанию нет.
        runCatching {
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS,
                pending(context),
            )
        }
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pending(context))
    }

    /** Ограничения батареи — в журнал при каждом запуске туннеля. */
    fun describeBackground(context: Context): String {
        val pm = context.getSystemService(PowerManager::class.java)
        val parts = mutableListOf<String>()
        val ignoring = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        parts += if (ignoring) "оптимизация батареи выключена ✓" else "оптимизация батареи ВКЛЮЧЕНА ✗"
        if (Build.VERSION.SDK_INT >= 28) {
            val am = context.getSystemService(ActivityManager::class.java)
            if (am?.isBackgroundRestricted == true) parts += "работа в фоне ЗАПРЕЩЕНА ✗"
            val usm = context.getSystemService(UsageStatsManager::class.java)
            usm?.appStandbyBucket?.let { parts += "группа ожидания ${bucketName(it)}" }
        }
        if (pm?.isPowerSaveMode == true) parts += "энергосбережение включено"
        return "[СИСТЕМА] Батарея: " + parts.joinToString(", ")
    }

    private fun bucketName(b: Int) = when (b) {
        UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "активное"
        UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "рабочее"
        UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "частое"
        UsageStatsManager.STANDBY_BUCKET_RARE -> "редкое ✗"
        45 -> "ограниченное ✗" // STANDBY_BUCKET_RESTRICTED, API 30
        else -> b.toString()
    }

    /**
     * Если система оптимизирует батарею для OBS, ночью приложение замораживают и VPN
     * не поднимается сам. Напоминание не чаще раза в сутки, по нажатию — разрешение.
     */
    fun warnIfRestricted(context: Context) {
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        val restricted = !pm.isIgnoringBatteryOptimizations(context.packageName) ||
            (Build.VERSION.SDK_INT >= 28 && context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true)
        if (!restricted) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_WARNED_AT, 0L) < 24 * 60 * 60_000L) return
        prefs.edit().putLong(KEY_WARNED_AT, now).apply()
        if (!NotificationHelper.hasPostNotificationsPermission(context)) return
        NotificationHelper.ensureAuxChannel(
            context, BATTERY_CHANNEL, "Работа в фоне",
            "Напоминание, если система может заморозить OBS ночью",
        )
        val open = runCatching {
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }.getOrNull()?.takeIf { it.resolveActivity(context.packageManager) != null }
            ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        val pi = PendingIntent.getActivity(
            context, 8, open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, BATTERY_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_connected)
            .setContentTitle("VPN может отключаться ночью")
            .setContentText("Разрешите OBS работать в фоне без ограничений батареи.")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Система может заморозить OBS, и VPN не поднимется сам после пропажи сети. " +
                        "Нажмите и разрешите работу без оптимизации батареи. На vivo ещё: " +
                        "Настройки → Батарея → Высокое энергопотребление в фоне → OBS."
                )
            )
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { context.getSystemService(NotificationManager::class.java)?.notify(BATTERY_NOTIFICATION_ID, n) }
    }
}

/** Будильник сторожа: передаёт проверку службе туннеля. */
class TunnelWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!TunnelManager.running.value) return
        runCatching {
            context.startService(Intent(context, TunnelService::class.java).apply { action = TunnelWatchdog.ACTION })
        }.onFailure { RawLog.add("[СТОРОЖ] Не удалось разбудить службу: ${it.message}") }
    }
}
