package com.wdtt.client.lite

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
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
import kotlinx.coroutines.flow.last
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Over-the-air updates: every 6 hours the app asks its servers for a newer OBS,
 * downloads it in the background and installs it through the system installer.
 * Android 12+ installs without a question once OBS installed itself before;
 * otherwise the system asks once (a notification when the app is closed).
 */
class AppUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        private const val WORK_NAME = "app-update"
        const val CHANNEL_ID = "app_update"
        const val NOTIFICATION_ID = 7301
        private const val PREFS = "obs_update"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AppUpdateWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            try {
                WorkManager.getInstance(context)
                    .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
            } catch (_: IllegalStateException) {
                // WorkManager is not initialized (JVM tests).
            }
        }

        /** The tunnel was on when the update started: it comes back after the restart. */
        fun markReconnect(context: Context, on: Boolean) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("reconnect", on).apply()

        fun takeReconnect(context: Context): Boolean {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val on = p.getBoolean("reconnect", false)
            p.edit().remove("reconnect").apply()
            return on
        }

        /**
         * Installs the downloaded APK through a PackageInstaller session. The result
         * comes to [UpdateInstallReceiver].
         */
        fun installSilently(context: Context, file: File, version: String) {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("obs.apk", 0, file.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java).putExtra("version", version)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(context, id, intent, flags)
                markReconnect(context, com.wdtt.client.TunnelManager.running.value)
                RawLog.add("[UPDATE] installing $version")
                session.commit(pi.intentSender)
            }
        }

        fun notify(context: Context, title: String, text: String, intent: Intent) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Обновления OBS", NotificationManager.IMPORTANCE_DEFAULT))
            }
            val pi = PendingIntent.getActivity(
                context, NOTIFICATION_ID, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_connected)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n) }
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val check = AppUpdate.check(ctx, AppUpdate.SOURCE_BACKGROUND)
        if (check !is AppUpdate.Check.Available) return Result.success()
        val release = check.release
        if (!AppUpdate.canInstall(ctx)) {
            notify(
                ctx, "Доступно обновление OBS ${release.version}",
                "Откройте приложение и разрешите установку обновлений.",
                Intent(ctx, MainActivity::class.java),
            )
            return Result.success()
        }
        val done = AppUpdate.download(ctx, release).last()
        if (done !is AppUpdate.Download.Done) return Result.retry()
        return runCatching { installSilently(ctx, done.file, release.version) }
            .fold({ Result.success() }, { RawLog.add("[UPDATE] install failed: ${it.message}"); Result.retry() })
    }
}

/** Result of the background install: asks the user when the system needs it. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val version = intent.getStringExtra("version").orEmpty()
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                if (MainActivity.isForeground) {
                    runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                } else {
                    AppUpdateWorker.notify(context, "Обновление OBS $version готово", "Нажмите, чтобы установить.", confirm)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> RawLog.add("[UPDATE] $version installed")
            else -> {
                AppUpdateWorker.markReconnect(context, false)
                RawLog.add("[UPDATE] install status $status: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
            }
        }
    }
}
