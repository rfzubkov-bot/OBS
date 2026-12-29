package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.SettingsStore

/**
 * 2.2.15: канал входа. В настройках выбирается основной канал (прямой, VK Teams, аккаунт VK, MAX);
 * если он недоступен, OBS временно переходит на следующий по кругу
 * прямой → VK Teams → аккаунт VK → MAX и снова пробует основной через [OVERRIDE_TTL_MS]
 * или когда пользователь сам выберет канал. Сама настройка не меняется.
 */
object ChannelFallback {
    /** Порядок перехода: прямой → VK Teams → аккаунт VK → MAX → снова прямой. */
    val ORDER = listOf(SettingsStore.VK_AUTH_DIRECT, SettingsStore.VK_AUTH_TEAMS, SettingsStore.VK_AUTH_ACCOUNT, SettingsStore.VK_AUTH_MAX)
    const val OVERRIDE_TTL_MS = 30 * 60_000L

    @Volatile private var override: String? = null
    @Volatile private var overrideAtMs = 0L
    private val tried = mutableSetOf<String>()

    fun name(mode: String): String = when (mode) {
        SettingsStore.VK_AUTH_ACCOUNT -> "аккаунт VK"
        SettingsStore.VK_AUTH_MAX -> "MAX"
        SettingsStore.VK_AUTH_DIRECT -> "прямой путь"
        else -> "VK Teams"
    }

    /** Канал для запуска: временная замена, если она ещё действует, иначе выбранный. */
    @Synchronized
    fun effective(saved: String, nowMs: Long = System.currentTimeMillis()): String {
        val o = override
        if (o != null && nowMs - overrideAtMs < OVERRIDE_TTL_MS) return o
        if (o != null) { override = null; tried.clear() }
        return SettingsStore.normalizeVkAuthMode(saved)
    }

    /** Пользователь выбрал канал — замена и список неудачных сбрасываются. */
    @Synchronized
    fun reset() { override = null; tried.clear() }

    /** 2.2.65: ошибка MAX означает, что нужен новый вход (сессия отклонена или потеряна). */
    fun maxLoginExpired(message: String): Boolean =
        message.contains("Войдите в MAX") || message.contains("Привяжите MAX")

    /**
     * Следующий канал после [failed]: по кругу от него, кроме уже не сработавших
     * и недоступных ([available]); null — пробовать больше нечего.
     */
    internal fun next(failed: String, tried: Set<String>, available: (String) -> Boolean): String? {
        val i = ORDER.indexOf(failed).coerceAtLeast(0)
        return (1 until ORDER.size).map { ORDER[(i + it) % ORDER.size] }
            .firstOrNull { it !in tried && it != failed && available(it) }
    }

    /** Канал [failed] не сработал: запомнить и выбрать следующий; null — переходить некуда. */
    @Synchronized
    fun onFailed(failed: String, available: (String) -> Boolean, nowMs: Long = System.currentTimeMillis()): String? {
        tried += failed
        val n = next(failed, tried, available) ?: run { override = null; tried.clear(); return null }
        override = n
        overrideAtMs = nowMs
        RawLog.add("[КАНАЛ] ${name(failed)} недоступен — временно через ${name(n)}")
        return n
    }

    /** Доступен ли канал на этом телефоне: вход в аккаунт VK есть, MAX привязан. */
    fun available(context: Context, mode: String, vkSignedIn: Boolean): Boolean = when (mode) {
        SettingsStore.VK_AUTH_ACCOUNT -> vkSignedIn || com.wdtt.client.vkauth.VkAccounts.hasBackup(context)
        SettingsStore.VK_AUTH_MAX -> com.wdtt.client.max.PersonalMax(context).let { it.bound() && !it.needsLogin() }
        else -> true
    }
}
