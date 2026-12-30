package com.wdtt.client.lite

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 2.2.63: система закрывает OBS с включённым VPN (отчёты 26–29.12: Huawei — iAware LowMem даже на
 * переднем плане, Realme — o-kill, Samsung — Chimera, Xiaomi — OneKeyClean и оптимизация батареи).
 * Одной оптимизации батареи мало: у трёх из четырёх она уже была выключена. Карточка говорит, что
 * включить именно на этой марке, и открывает нужный экран.
 */
object BackgroundGuard {
    enum class Brand { HUAWEI, HONOR, OPPO, SAMSUNG, XIAOMI, VIVO, OTHER }

    data class Hint(val brand: Brand, val title: String, val text: String, val batteryFirst: Boolean)

    private const val PREFS = "obs_background_guard"
    /** «Готово» прячет карточку; новая выгрузка с включённым VPN покажет её снова. */
    private const val KEY_KILL_MS = "kill_ms"
    private const val KEY_KILLS = "kills"
    private const val KEY_DONE_MS = "done_ms"

    val hint = MutableStateFlow<Hint?>(null)

    internal fun brand(maker: String): Brand = when (maker.lowercase()) {
        "huawei" -> Brand.HUAWEI
        "honor" -> Brand.HONOR
        "oppo", "realme", "oneplus" -> Brand.OPPO
        "samsung" -> Brand.SAMSUNG
        "xiaomi", "redmi", "poco" -> Brand.XIAOMI
        "vivo", "iqoo" -> Brand.VIVO
        else -> Brand.OTHER
    }

    /**
     * Выгрузка в счёт: VPN был включён, и это не падение, не обновление и не сам OBS.
     * Коды — ApplicationExitInfo.REASON_*.
     */
    internal fun counts(reason: Int, vpnOn: Boolean?): Boolean =
        vpnOn == true && reason !in setOf(1, 4, 5, 6, 7, 15, 16)

    internal fun hintFor(brand: Brand, batteryRestricted: Boolean): Hint {
        val text = when (brand) {
            Brand.HUAWEI, Brand.HONOR ->
                "Настройки → Батарея → Запуск приложений → ОБС: выключите «Автоматически» и включите все три " +
                    "переключателя. Режим энергосбережения тоже закрывает ОБС — выключите его."
            Brand.OPPO ->
                "Настройки → Батарея → Управление расходом (или «Использование батареи») → ОБС: разрешите работу " +
                    "в фоне и автозапуск. В недавних приложениях закрепите ОБС замочком."
            Brand.SAMSUNG ->
                "Настройки → Батарея → Ограничения фонового использования → «Приложения без спящего режима» → " +
                    "добавьте ОБС."
            Brand.XIAOMI ->
                "Настройки → Приложения → ОБС: включите «Автозапуск», а в «Контроле активности» выберите " +
                    "«Нет ограничений». В недавних приложениях закрепите ОБС замочком."
            Brand.VIVO ->
                "Настройки → Батарея → Высокое энергопотребление в фоне → включите ОБС."
            Brand.OTHER ->
                "Разрешите ОБС работать в фоне без ограничений батареи."
        }
        val first = if (batteryRestricted) "Сначала разрешите работу без оптимизации батареи. " else ""
        return Hint(brand, "Система закрывает ОБС", first + text, batteryRestricted)
    }

    fun batteryRestricted(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return !pm.isIgnoringBatteryOptimizations(context.packageName) ||
            (Build.VERSION.SDK_INT >= 28 && context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true)
    }

    /** Из [ExitReasons]: система закрыла OBS. */
    fun onExit(context: Context, reason: Int, timestamp: Long, vpnOn: Boolean?) {
        if (!counts(reason, vpnOn)) return
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit().putLong(KEY_KILL_MS, maxOf(timestamp, p.getLong(KEY_KILL_MS, 0L)))
            .putInt(KEY_KILLS, p.getInt(KEY_KILLS, 0) + 1).apply()
    }

    internal fun due(killMs: Long, doneMs: Long, nowMs: Long, restricted: Boolean): Boolean =
        (killMs > doneMs && nowMs - killMs < 7 * 24 * 3600_000L) || (restricted && nowMs - doneMs > 24 * 3600_000L)

    /** При открытии приложения: показать карточку, если была выгрузка с VPN или фон ограничен. */
    fun refresh(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val restricted = batteryRestricted(context)
        hint.value = if (due(p.getLong(KEY_KILL_MS, 0L), p.getLong(KEY_DONE_MS, 0L), System.currentTimeMillis(), restricted))
            hintFor(brand(Build.MANUFACTURER), restricted) else null
    }

    fun done(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_DONE_MS, System.currentTimeMillis()).apply()
        hint.value = null
        RawLog.add("[СИСТЕМА] Подсказка о работе в фоне закрыта («Готово»)")
    }

    private fun component(pkg: String, cls: String) = Intent().setComponent(ComponentName(pkg, cls))

    /** Экран марки; если оболочка его не знает — следующий, в конце карточка приложения. */
    fun openSettings(context: Context, h: Hint) {
        val pkg = context.packageName
        val battery = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg"))
        val brand = when (h.brand) {
            Brand.HUAWEI -> listOf(
                component("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                component("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            )
            Brand.HONOR -> listOf(
                component("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                component("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            )
            Brand.OPPO -> listOf(
                component("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                component("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
                component("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            )
            Brand.SAMSUNG -> listOf(
                component("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                component("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            )
            Brand.XIAOMI -> listOf(
                component("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                component("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                    .putExtra("package_name", pkg).putExtra("package_label", "ОБС"),
            )
            Brand.VIVO -> listOf(
                component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            )
            Brand.OTHER -> emptyList()
        }
        val candidates = (if (h.batteryFirst || h.brand == Brand.OTHER) listOf(battery) else emptyList()) + brand +
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        for (i in candidates) {
            if (runCatching { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) {
                RawLog.add("[СИСТЕМА] Подсказка о работе в фоне: открыт экран ${i.component?.className ?: i.action}")
                return
            }
        }
    }
}
