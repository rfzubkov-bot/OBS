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
import com.wdtt.client.MainActivity
import com.wdtt.client.R

/**
 * Журнал после сбоя (2.2.13, как в RawlineMobile): туннель остановился не по воле
 * пользователя — уведомление с кнопкой «Отправить журнал». Журнал уходит тем же
 * путём, что из настроек (пароли и токены скрыты).
 */
object FailureReport {
    const val ACTION_SHARE_LOGS = "com.wdtt.client.SHARE_LOGS"
    private const val CHANNEL_ID = "tunnel_failure"
    private const val NOTIFICATION_ID = 7302
    private const val MIN_GAP_MS = 30 * 60_000L
    @Volatile private var lastShownMs = 0L

    /** Остановили сами (кнопка, плитка, пауза, перезапуск…) — это не сбой. */
    private val USER_REASONS = listOf(
        "кнопка", "плитка", "виджет", "ярлык", "перезапуск", "пауза", "переключение", "wi‑fi", "wi-fi",
        "обновлен", "пользовател", "профиль сменён", "смена профиля",
        // 2.2.20: временный переход на другой канал входа — не обрыв, подключение продолжается.
        "переход на",
    )

    internal fun isFailure(reason: String?): Boolean {
        val r = reason?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        return USER_REASONS.none { it in r }
    }

    internal fun due(lastMs: Long, nowMs: Long): Boolean = lastMs == 0L || nowMs - lastMs >= MIN_GAP_MS

    fun onStopped(context: Context, reason: String?) {
        if (!isFailure(reason)) return
        val now = System.currentTimeMillis()
        if (!due(lastShownMs, now)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        lastShownMs = now
        val app = context.applicationContext
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Сбои подключения", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val share = PendingIntent.getActivity(
            app, NOTIFICATION_ID,
            Intent(app, MainActivity::class.java).setAction(ACTION_SHARE_LOGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = "Причина: ${reason.orEmpty().take(140)}. Отправьте журнал — по нему видно, что случилось."
        val n = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_waiting)
            .setContentTitle("Подключение OBS оборвалось")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(share)
            .addAction(R.drawable.ic_stat_waiting, "Отправить журнал", share)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, n) }
        RawLog.add("[СБОЙ] Туннель остановился: ${reason.orEmpty().take(140)} — предложено отправить журнал")
    }
}
