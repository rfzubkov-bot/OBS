package com.wdtt.client

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object NotificationHelper {
    const val TUNNEL_CHANNEL_ID = "wdtt_tunnel_v5"
    /** Уведомление о подключении выключено: пустое, беззвучное, без экрана блокировки. */
    const val QUIET_CHANNEL_ID = "obs_tunnel_quiet"

    fun hasPostNotificationsPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun areNotificationsEnabled(context: Context): Boolean {
        if (!hasPostNotificationsPermission(context)) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun ensureTunnelChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(TUNNEL_CHANNEL_ID)
        if (existing != null && existing.importance >= NotificationManager.IMPORTANCE_DEFAULT) {
            return
        }
        val channel = NotificationChannel(
            TUNNEL_CHANNEL_ID,
            "OBS Туннель",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Статус VPN-туннеля и переподключение"
            setShowBadge(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun ensureQuietChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(QUIET_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            QUIET_CHANNEL_ID,
            "OBS работает (без уведомления)",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "Когда уведомление о подключении выключено в настройках OBS"
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_SECRET
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private const val VPN_FAILED_CHANNEL = "obs_vpn_failed"
    private const val VPN_FAILED_ID = 4107

    /** VPN не создался — туннель остановлен; без этого клиент мог часами работать вхолостую. */
    fun notifyVpnFailed(context: Context, reason: String) {
        ensureAuxChannel(context, VPN_FAILED_CHANNEL, "Ошибки подключения", "Когда VPN не удалось запустить")
        val open = android.app.PendingIntent.getActivity(
            context, 9,
            android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = androidx.core.app.NotificationCompat.Builder(context, VPN_FAILED_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_connected)
            .setContentTitle("VPN не запущен")
            .setContentText(reason)
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(reason))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { context.getSystemService(NotificationManager::class.java)?.notify(VPN_FAILED_ID, n) }
    }

    fun ensureAuxChannel(context: Context, channelId: String, name: String, description: String) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            channelId,
            name,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            this.description = description
            setShowBadge(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    fun openAppNotificationSettings(context: Context) {
        val intent = Intent().apply {
            when {
                Build.VERSION.SDK_INT >= 26 -> {
                    action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
                else -> {
                    action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                    data = Uri.fromParts("package", context.packageName, null)
                }
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
