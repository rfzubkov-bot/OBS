package com.wdtt.client.lite

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.wdtt.client.MainActivity
import com.wdtt.client.R
import com.wdtt.client.servers.AdminApi
import com.wdtt.client.servers.OwnServerStore
import java.util.concurrent.TimeUnit

/**
 * 2.2.29: раз в час проверяет свои серверы (только у владельца они есть) и
 * предупреждает, если сервер не ответил два раза подряд.
 */
class ServerWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        private const val WORK_NAME = "server-watch"
        private const val CHANNEL_ID = "server"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ServerWatchWorker>(1, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            try {
                WorkManager.getInstance(context)
                    .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
            } catch (_: IllegalStateException) {
                // WorkManager is not initialized (no startup provider, e.g. in JVM tests).
            }
        }

        /**
         * Счёт неудач подряд. -1 — сервер ещё ни разу не отвечал: о таком не
         * предупреждаем (старая версия или неверные настройки, а не сбой).
         */
        fun next(fails: Int, answered: Boolean): Int = when {
            answered -> 0
            fails < 0 -> -1
            else -> fails + 1
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val servers = OwnServerStore(ctx).all()
        if (servers.isEmpty()) return Result.success()
        val prefs = ctx.getSharedPreferences("server_watch", Context.MODE_PRIVATE)
        for (server in servers) {
            val answered = AdminApi.serverInfo(server).isSuccess
            // Нет интернета у телефона — сервер ни при чём.
            if (!answered && !InternetCheck.direct()) continue
            val fails = next(prefs.getInt(server.id, -1), answered)
            prefs.edit().putInt(server.id, fails).apply()
            if (answered) NotificationManagerCompat.from(ctx).cancel(server.id.hashCode())
            if (fails == 2) notify(ctx, server.id, server.name.ifBlank { "Сервер" })
        }
        return Result.success()
    }

    private fun notify(ctx: Context, serverId: String, title: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Состояние сервера", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_connected)
            .setContentTitle(title)
            .setContentText("Сервер не отвечает.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(serverId.hashCode(), notification)
        } catch (_: SecurityException) {
        }
    }
}
