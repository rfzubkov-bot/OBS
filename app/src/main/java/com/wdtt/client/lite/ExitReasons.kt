package com.wdtt.client.lite

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Почему Android в прошлый раз остановил OBS (2.2.1, идея из WDTT-Plus v18).
 *
 * Система хранит причины завершения процесса; при запуске приложения пишем в журнал
 * новые с прошлого раза — так видно, кто остановил VPN ночью: заморозка, нехватка
 * памяти, ограничение батареи, падение или обновление. Android 11+.
 */
object ExitReasons {
    private const val PREFS = "obs_exit_reasons"
    private const val KEY_SEEN = "last_seen_ms"

    /** Человеческое описание причины; коды — ApplicationExitInfo.REASON_*. */
    fun describe(reason: Int, importanceForeground: Boolean, description: String?): String {
        val text = when (reason) {
            1 -> "процесс завершился сам"                       // EXIT_SELF
            2 -> "сигнал системы"                                // SIGNALED
            3 -> "нехватка памяти (Android выгрузил приложение)" // LOW_MEMORY
            4 -> "падение приложения"                            // CRASH
            5 -> "падение нативного кода (клиент)"               // CRASH_NATIVE
            6 -> "приложение не отвечало (ANR)"                  // ANR
            7 -> "ошибка запуска"                                // INITIALIZATION_FAILURE
            8 -> "изменились разрешения"                         // PERMISSION_CHANGE
            9 -> "слишком много ресурсов (система ограничила)"   // EXCESSIVE_RESOURCE_USAGE
            10 -> "остановлено пользователем"                    // USER_REQUESTED
            11 -> "пользователь сменился или вышел"              // USER_STOPPED
            12 -> "зависимость остановлена"                      // DEPENDENCY_DIED
            13 -> "остановлено системой (энергосбережение / фоновые ограничения)" // OTHER
            14 -> "заморожено системой"                          // FREEZER
            15 -> "пакет обновлён или изменён"                   // PACKAGE_STATE_CHANGE
            16 -> "приложение обновлено"                         // PACKAGE_UPDATED
            else -> "причина неизвестна (код $reason)"
        }
        val where = if (importanceForeground) "на переднем плане" else "в фоне"
        val extra = description?.trim()?.takeIf { it.isNotEmpty() }?.let { " — $it" } ?: ""
        return "$text, $where$extra"
    }

    fun logSinceLastStart(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val app = context.applicationContext
            val am = app.getSystemService(ActivityManager::class.java) ?: return
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val seen = prefs.getLong(KEY_SEEN, 0L)
            val fresh = am.getHistoricalProcessExitReasons(app.packageName, 0, 32)
                // Служебные процессы WebView система останавливает постоянно: это не OBS.
                .filter { it.timestamp > seen && "sandboxed_process" !in it.processName }
                .sortedBy { it.timestamp }
            if (fresh.isEmpty()) return
            prefs.edit().putLong(KEY_SEEN, fresh.last().timestamp).apply()
            // 2.2.63: выгрузки с включённым VPN — для подсказки, что разрешить на этой марке.
            if (seen != 0L) for (info in fresh) BackgroundGuard.onExit(app, info.reason, info.timestamp, UptimeLog.wasOn(app, info.timestamp))
            // Первый запуск с этой функцией: только последняя причина, без всей истории.
            val shown = if (seen == 0L) fresh.takeLast(1) else fresh.takeLast(4)
            val fmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)
            for (info in shown) {
                val proc = info.processName.substringAfter(app.packageName).ifEmpty { "приложение" }
                val fg = info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                RawLog.add(
                    "[СИСТЕМА] Android остановил ОБС (${fmt.format(Date(info.timestamp))}, $proc): " +
                        describe(info.reason, fg, info.description) +
                        when (UptimeLog.wasOn(app, info.timestamp)) {
                            true -> " · VPN был включён"
                            false -> " · VPN был отключён"
                            null -> ""
                        }
                )
            }
        }
    }

}
