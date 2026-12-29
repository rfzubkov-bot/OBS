package com.wdtt.client.lite

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 2.2.63: почему обновление не ставится само (отчёты 26–29.12: Samsung A56, Realme, Xiaomi застряли
 * на старых версиях). Окно установки само не открывается: обновление тихое. Вместо него карточка
 * обновления показывает, что один раз настроить, и кнопку на нужный экран; дальше OBS обновляется сам.
 */
object UpdateBlock {
    enum class Kind {
        /** Нет разрешения «Установка неизвестных приложений». */
        PERMISSION,
        /** OBS ещё не ставил себя сам (Android 12+ без этого спрашивает) — подтвердить один раз. */
        CONFIRM_ONCE,
        /** Samsung: «Автоблокировщик» (Auto Blocker) запрещает установку не из магазина. */
        SAMSUNG_BLOCKER,
        /** Проверка установки (Play Защита или защита оболочки) отклонила файл. */
        VERIFICATION,
        /** Xiaomi/Redmi/POCO: MIUI/HyperOS не дала установить из фона. */
        XIAOMI,
        OTHER,
    }

    data class Hint(val kind: Kind, val text: String, val settingsButton: String?)

    private const val PREFS = "obs_update_block"

    val hint = MutableStateFlow<Hint?>(null)

    private fun xiaomi(maker: String) = maker.lowercase().let { it == "xiaomi" || it == "redmi" || it == "poco" }

    internal fun classify(message: String?, maker: String): Kind {
        val m = message.orEmpty()
        return when {
            m.contains("unknown source", ignoreCase = true) && maker.equals("samsung", ignoreCase = true) -> Kind.SAMSUNG_BLOCKER
            m.contains("VERIFICATION_FAILURE") -> Kind.VERIFICATION
            m.contains("Permission denied", ignoreCase = true) && xiaomi(maker) -> Kind.XIAOMI
            else -> Kind.OTHER
        }
    }

    internal fun hintFor(kind: Kind, message: String? = null): Hint = when (kind) {
        Kind.PERMISSION -> Hint(kind,
            "Чтобы обновления ставились сами, разрешите OBS устанавливать приложения.", "Разрешить")
        Kind.CONFIRM_ONCE -> Hint(kind,
            "Нажмите «Обновить» и подтвердите установку один раз — дальше OBS будет обновляться сам.", null)
        Kind.SAMSUNG_BLOCKER -> Hint(kind,
            "Обновление блокирует «Автоблокировщик» Samsung. Выключите его: Настройки → Безопасность и " +
                "конфиденциальность → Автоблокировщик, затем нажмите «Обновить». Дальше обновления будут ставиться сами.",
            "Открыть настройки")
        Kind.VERIFICATION -> Hint(kind,
            "Защита телефона не пропустила обновление. Выключите проверку приложений при установке " +
                "(Play Защита, а на realme и OPPO — в настройках безопасности), затем нажмите «Обновить».",
            "Открыть настройки")
        Kind.XIAOMI -> Hint(kind,
            "Xiaomi не дал установить обновление. Разрешите OBS «Установку неизвестных приложений» и " +
                "«Отображать всплывающие окна в фоне» (Другие разрешения), затем нажмите «Обновить».",
            "Открыть настройки")
        Kind.OTHER -> Hint(kind,
            "Обновление не установилось" + (message?.substringBefore(':')?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") +
                ". Нажмите «Обновить».", null)
    }

    fun set(context: Context, kind: Kind, version: String, message: String? = null) {
        val h = hintFor(kind, message)
        hint.value = h
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("kind", kind.name).putString("version", version).putString("message", message).apply()
        RawLog.add("[UPDATE] не ставится само ($kind): ${message ?: "-"} · ${installerInfo(context)}")
    }

    fun clear(context: Context) {
        hint.value = null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** После перезапуска приложения подсказка остаётся, пока предлагается та же версия. */
    fun restore(context: Context, availableVersion: String?) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v = p.getString("version", null)
        val kind = p.getString("kind", null)?.let { runCatching { Kind.valueOf(it) }.getOrNull() }
        if (kind == null || v == null) return
        if (availableVersion != v) { clear(context); return }
        if (hint.value == null) hint.value = hintFor(kind, p.getString("message", null))
    }

    /** Кто установил OBS: «тихо» Android 12+ ставит, только если это сам OBS и разрешение дано. */
    fun installer(context: Context): String? = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(context.packageName).installingPackageName
        else @Suppress("DEPRECATION") pm.getInstallerPackageName(context.packageName)
    }.getOrNull()

    fun silentPossible(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 31 && AppUpdate.canInstall(context) && installer(context) == context.packageName

    fun installerInfo(context: Context): String {
        val who = installer(context)
        val source = when (who) {
            null -> "неизвестно"
            context.packageName -> "сам OBS"
            else -> who
        }
        return "установщик: $source, разрешение на установку: ${if (AppUpdate.canInstall(context)) "да" else "нет"}, " +
            "тихая установка: ${if (silentPossible(context)) "возможна" else "нужно подтверждение"}, " +
            "Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.DISPLAY}"
    }

    /** Экран настроек для подсказки; если оболочка его не знает — карточка приложения. */
    fun openSettings(context: Context, kind: Kind) {
        val pkg = context.packageName
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        val candidates = when (kind) {
            Kind.PERMISSION -> listOf(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$pkg")))
            Kind.SAMSUNG_BLOCKER, Kind.VERIFICATION -> listOf(Intent(Settings.ACTION_SECURITY_SETTINGS))
            Kind.XIAOMI -> listOf(
                Intent("miui.intent.action.APP_PERM_EDITOR")
                    .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                    .putExtra("extra_pkgname", pkg),
            )
            else -> emptyList()
        } + details
        for (i in candidates) {
            if (runCatching { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
    }
}
