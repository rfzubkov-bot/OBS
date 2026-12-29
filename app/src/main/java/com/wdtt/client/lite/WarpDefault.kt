package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import kotlinx.coroutines.flow.first

/**
 * 2.2.71: профиль WARP есть у всех по умолчанию. Один раз после установки или обновления
 * OBS регистрирует WARP в Cloudflare и добавляет профиль. Удалили профиль — больше не
 * добавляется. Не вышло (нет сети) — повтор при следующем запуске.
 */
object WarpDefault {
    private const val PREFS = "warp_default"
    private const val DONE = "done"

    suspend fun ensure(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(DONE, false)) return
        val store = ProfilesStore(context)
        if (store.profiles.first().any { it.isWarp }) {
            prefs.edit().putBoolean(DONE, true).apply()
            return
        }
        WarpRegistration.register().onSuccess { warp ->
            store.saveProfile(warp)
            // Профиля ещё не было — WARP становится выбранным, иначе выбор не трогаем.
            val settings = SettingsStore(context)
            val current = settings.currentProfileId.first()
            if (current.isBlank() || store.getProfileOnce(current) == null) store.applyProfile(context, warp.id)
            prefs.edit().putBoolean(DONE, true).apply()
            RawLog.add("[WARP] Профиль WARP добавлен по умолчанию")
        }
    }
}
