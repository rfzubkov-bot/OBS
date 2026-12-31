package com.wdtt.client.lite

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.liteStore: DataStore<Preferences> by preferencesDataStore("lite")

/** Subscription facts for one profile, as last reported by the server. */
data class SubscriptionInfo(
    /** Unix seconds; 0 — the subscription has no end date. */
    val expiresAt: Long,
    val maxDevices: Int,
    val boundDevices: Int,
    /** Unix ms of the last successful server answer. */
    val checkedAt: Long,
    /** Current VK call hash of the key on the server; empty — the server does not report it. */
    val vkHash: String = "",
    /** Client name the server owner gave the key; empty — none or an older server. */
    val label: String = "",
)

/** Settings that exist only in qWDTT Client: power level, expiry warnings, cached subscription data. */
class LiteSettings(context: Context) {
    private val store = context.applicationContext.liteStore

    companion object {
        private val POWER = intPreferencesKey("power_level")
        private val POWER_AUTO = booleanPreferencesKey("power_auto")
        private val WARN_ENABLED = booleanPreferencesKey("expiry_warn_enabled")
        private val WARN_DAYS = intPreferencesKey("expiry_warn_days")
        private val CONNECT_ON_BOOT = booleanPreferencesKey("connect_on_boot")
        private val TRUSTED_WIFI = booleanPreferencesKey("trusted_wifi")
        private val TRUSTED_SSIDS = androidx.datastore.preferences.core.stringSetPreferencesKey("trusted_wifi_ssids")
        private val CONNECTION_NOTIFICATION = booleanPreferencesKey("connection_notification")
        private val LIQUID_GLASS = booleanPreferencesKey("liquid_glass_v2")
        private val HAPTICS = booleanPreferencesKey("haptics")
        private val MAGNET = booleanPreferencesKey("magnet_v2")
        private val GLASS_TRANSPARENCY = androidx.datastore.preferences.core.floatPreferencesKey("glass_transparency_v2")
        private val ADMIN_MODE = booleanPreferencesKey("admin_mode")
        private val OBS_RAW = booleanPreferencesKey("obs_raw")
        private val BATTERY_SAVER = booleanPreferencesKey("battery_saver")
        private val SLEEP_MODE = androidx.datastore.preferences.core.stringPreferencesKey("sleep_mode")
        private val PAUSE_ON_WEAK = booleanPreferencesKey("pause_on_weak_network")
        private val TURN_SPLIT = booleanPreferencesKey("turn_split")
        private val LAN_PROXY = booleanPreferencesKey("lan_proxy")
        private val RESTART_HOURS = intPreferencesKey("restart_hours")
        const val DEFAULT_GLASS_TRANSPARENCY = 0.5f
        const val DEFAULT_WARN_DAYS = 3
        val WARN_DAY_CHOICES = listOf(1, 3, 7)

        private fun expiresKey(id: String) = longPreferencesKey("sub_expires_$id")
        private fun maxDevKey(id: String) = intPreferencesKey("sub_max_dev_$id")
        private fun boundDevKey(id: String) = intPreferencesKey("sub_bound_dev_$id")
        private fun checkedKey(id: String) = longPreferencesKey("sub_checked_$id")
        /** Expiry date the last warning was shown for, so each date warns once. */
        private fun warnedKey(id: String) = longPreferencesKey("sub_warned_for_$id")
        /** Call hashes the server gave the profile last time, to tell them from hand-added ones. */
        private fun serverHashesKey(id: String) = androidx.datastore.preferences.core.stringPreferencesKey("sub_server_hashes_$id")
        /** Profile name last taken from the server, to tell it from a name the user typed. */
        private fun serverNameKey(id: String) = androidx.datastore.preferences.core.stringPreferencesKey("sub_server_name_$id")
    }

    /** Admin mode: every tab (bypass, server). Off — the simple user layout with three tabs. */
    val adminMode: Flow<Boolean> = store.data.map { it[ADMIN_MODE] ?: false }
    suspend fun saveAdminMode(on: Boolean) = store.edit { it[ADMIN_MODE] = on }

    /** OBS keys connect over RAW (IP packets without WireGuard) instead of WireGuard. */
    val obsRaw: Flow<Boolean> = store.data.map { it[OBS_RAW] ?: true }
    suspend fun saveObsRaw(on: Boolean) = store.edit { it[OBS_RAW] = on }

    /** «Отложить» on the update banner: version and the time it stays hidden until. */
    val updatePostponed: Flow<Pair<String, Long>?> = store.data.map { prefs ->
        val raw = prefs[androidx.datastore.preferences.core.stringPreferencesKey("update_postponed")] ?: return@map null
        val v = raw.substringBefore('|'); val until = raw.substringAfter('|').toLongOrNull() ?: return@map null
        v to until
    }
    suspend fun postponeUpdate(version: String, untilMs: Long) = store.edit {
        it[androidx.datastore.preferences.core.stringPreferencesKey("update_postponed")] = "$version|$untilMs"
    }

    /** «Авто»: switch to the next profile when the active one does not work for 15 s. */
    val autoSwitch: Flow<Boolean> = store.data.map { it[androidx.datastore.preferences.core.booleanPreferencesKey("auto_switch")] ?: false }
    suspend fun saveAutoSwitch(on: Boolean) = store.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("auto_switch")] = on }

    /** Owner's order of a server's clients: short hashes of the key passwords. */
    fun keyOrder(serverId: String): Flow<List<String>> = store.data.map { prefs ->
        prefs[androidx.datastore.preferences.core.stringPreferencesKey("key_order_$serverId")]
            ?.split(',')?.filter { it.isNotBlank() }.orEmpty()
    }
    suspend fun saveKeyOrder(serverId: String, ids: List<String>) = store.edit {
        it[androidx.datastore.preferences.core.stringPreferencesKey("key_order_$serverId")] = ids.joinToString(",")
    }

    /**
     * OBS profiles whose server gave no RAW config (no RAW listener): they connect over
     * WireGuard even with «Режим RAW» on. Remembered for a day, then RAW is tried again.
     */
    suspend fun noRawUntil(profileId: String): Long =
        store.data.first()[androidx.datastore.preferences.core.longPreferencesKey("no_raw_$profileId")] ?: 0L
    suspend fun markNoRaw(profileId: String, untilMs: Long) =
        store.edit { it[androidx.datastore.preferences.core.longPreferencesKey("no_raw_$profileId")] = untilMs }

    /** The network-type permission was asked for once on the home screen. */
    val phoneStateAsked: Flow<Boolean> = store.data.map { it[booleanPreferencesKey("phone_state_asked")] ?: false }
    suspend fun markPhoneStateAsked() = store.edit { it[booleanPreferencesKey("phone_state_asked")] = true }

    /** Pause the tunnel on EDGE/2G and resume by itself on 3G and faster or Wi-Fi. */
    val pauseOnWeak: Flow<Boolean> = store.data.map { it[PAUSE_ON_WEAK] ?: true }
    suspend fun savePauseOnWeak(on: Boolean) = store.edit { it[PAUSE_ON_WEAK] = on }

    /** 3.0.8, эксперимент: дробить первый запрос к TURN по TCP. */
    val turnSplit: Flow<Boolean> = store.data.map { it[TURN_SPLIT] ?: false }
    suspend fun saveTurnSplit(on: Boolean) = store.edit { it[TURN_SPLIT] = on }

    /** 3.0.8: прокси для своей сети вместо VPN на этом телефоне. */
    val lanProxy: Flow<Boolean> = store.data.map { it[LAN_PROXY] ?: false }
    suspend fun saveLanProxy(on: Boolean) = store.edit { it[LAN_PROXY] = on }

    /** 3.0.8: переподключаться каждые N часов, 0 — выключено. */
    val restartHours: Flow<Int> = store.data.map { it[RESTART_HOURS] ?: 0 }
    suspend fun saveRestartHours(hours: Int) = store.edit { it[RESTART_HOURS] = hours }

    /**
     * Battery saving: while the screen is off and nothing is transferred the phone may
     * sleep (no CPU and Wi-Fi locks); the tunnel checks itself when the screen turns on.
     */
    val batterySaver: Flow<Boolean> = store.data.map { it[BATTERY_SAVER] ?: false }
    suspend fun saveBatterySaver(on: Boolean) = store.edit { it[BATTERY_SAVER] = on }

    /** Режим при выключенном экране (2.2.1); прежний переключатель «Экономия батареи» = «Экономия». */
    val sleepMode: Flow<String> = store.data.map {
        SleepMode.normalize(it[SLEEP_MODE] ?: if (it[BATTERY_SAVER] == true) SleepMode.SAVING else SleepMode.BALANCED)
    }
    suspend fun saveSleepMode(mode: String) = store.edit {
        val m = SleepMode.normalize(mode)
        it[SLEEP_MODE] = m
        it[BATTERY_SAVER] = m == SleepMode.SAVING
    }

    val powerLevel: Flow<PowerLevel> = store.data.map { PowerLevel.fromIndex(it[POWER] ?: PowerLevel.Default.ordinal) }
    suspend fun savePowerLevel(level: PowerLevel) = store.edit { it[POWER] = level.ordinal }

    val powerAuto: Flow<Boolean> = store.data.map { it[POWER_AUTO] ?: false }
    suspend fun savePowerAuto(enabled: Boolean) = store.edit { it[POWER_AUTO] = enabled }

    val warnEnabled: Flow<Boolean> = store.data.map { it[WARN_ENABLED] ?: true }
    val warnDays: Flow<Int> = store.data.map { it[WARN_DAYS] ?: DEFAULT_WARN_DAYS }
    suspend fun saveWarnEnabled(enabled: Boolean) = store.edit { it[WARN_ENABLED] = enabled }
    suspend fun saveWarnDays(days: Int) = store.edit { it[WARN_DAYS] = days }

    /** Beta: liquid glass tab bar (Android 13+). */
    // 2.2.11: настройка вернулась (ключи *_v2: значения до 2.2.3 не подхватываются), по умолчанию вкл.
    val liquidGlass: Flow<Boolean> = store.data.map { it[LIQUID_GLASS] ?: true }
    suspend fun saveLiquidGlass(enabled: Boolean) = store.edit { it[LIQUID_GLASS] = enabled }
    /** 0 — frosted, 1 — almost clear. */
    val glassTransparency: Flow<Float> = store.data.map { it[GLASS_TRANSPARENCY] ?: DEFAULT_GLASS_TRANSPARENCY }
    suspend fun saveGlassTransparency(value: Float) = store.edit { it[GLASS_TRANSPARENCY] = value.coerceIn(0f, 1f) }

    /** Beta: magnet motion (accelerating pull to stops, snapping lists); on by default. */
    // 2.2.11: настройка вернулась, по умолчанию вкл.
    val magnet: Flow<Boolean> = store.data.map { it[MAGNET] ?: true }
    suspend fun saveMagnet(enabled: Boolean) = store.edit { it[MAGNET] = enabled }

    /** Vibration on presses, switches and results; on by default. */
    // 2.2.3: настройки нет — вибрация всегда включена (системный «Отклик на касание» её выключает).
    val haptics: Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true)
    suspend fun saveHaptics(enabled: Boolean) = store.edit { it[HAPTICS] = enabled }

    /** Pause on trusted Wi‑Fi networks, and the networks (names). */
    val trustedWifi: Flow<Boolean> = store.data.map { it[TRUSTED_WIFI] ?: false }
    val trustedSsids: Flow<Set<String>> = store.data.map { it[TRUSTED_SSIDS] ?: emptySet() }
    suspend fun saveTrustedWifi(enabled: Boolean) = store.edit { it[TRUSTED_WIFI] = enabled }
    suspend fun addTrustedSsid(ssid: String) = store.edit {
        val clean = TrustedWifi.sanitize(ssid)
        if (clean.isEmpty()) return@edit
        val now = it[TRUSTED_SSIDS] ?: emptySet()
        if (now.none { s -> s.equals(clean, ignoreCase = true) }) it[TRUSTED_SSIDS] = now + clean
    }
    suspend fun removeTrustedSsid(ssid: String) = store.edit {
        it[TRUSTED_SSIDS] = (it[TRUSTED_SSIDS] ?: emptySet()) - ssid
    }

    /**
     * Уведомление о подключении. Выключено — Android всё равно держит уведомление работающей
     * службы, но оно пустое и беззвучное: канал наименьшей важности, без состояния, кнопки
     * и экрана блокировки.
     */
    val connectionNotification: Flow<Boolean> = store.data.map { it[CONNECTION_NOTIFICATION] ?: true }
    suspend fun saveConnectionNotification(on: Boolean) = store.edit { it[CONNECTION_NOTIFICATION] = on }

    val connectOnBoot: Flow<Boolean> = store.data.map { it[CONNECT_ON_BOOT] ?: false }
    suspend fun saveConnectOnBoot(enabled: Boolean) = store.edit { it[CONNECT_ON_BOOT] = enabled }

    fun subscription(profileId: String): Flow<SubscriptionInfo?> = store.data.map { p ->
        val checked = p[checkedKey(profileId)] ?: return@map null
        SubscriptionInfo(
            expiresAt = p[expiresKey(profileId)] ?: 0L,
            maxDevices = p[maxDevKey(profileId)] ?: 1,
            boundDevices = p[boundDevKey(profileId)] ?: 0,
            checkedAt = checked,
        )
    }

    /** The server answered «key not accepted» for the profile (ms); 0 — accepted or unknown. */
    fun keyRejectedAt(profileId: String): Flow<Long> =
        store.data.map { it[longPreferencesKey("sub_rejected_$profileId")] ?: 0L }
    suspend fun markKeyRejected(profileId: String) =
        store.edit { it[longPreferencesKey("sub_rejected_$profileId")] = System.currentTimeMillis() }

    suspend fun saveSubscription(profileId: String, info: SubscriptionInfo) = store.edit { p ->
        p[expiresKey(profileId)] = info.expiresAt
        p[maxDevKey(profileId)] = info.maxDevices
        p[boundDevKey(profileId)] = info.boundDevices
        p[checkedKey(profileId)] = info.checkedAt
        p.remove(longPreferencesKey("sub_rejected_$profileId"))
    }

    suspend fun serverHashes(profileId: String): List<String> =
        (store.data.first()[serverHashesKey(profileId)] ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }

    suspend fun saveServerHashes(profileId: String, hashes: List<String>) =
        store.edit { it[serverHashesKey(profileId)] = hashes.joinToString(",") }

    suspend fun serverName(profileId: String): String = store.data.first()[serverNameKey(profileId)] ?: ""
    suspend fun saveServerName(profileId: String, name: String) =
        store.edit { it[serverNameKey(profileId)] = name }

    suspend fun warnedFor(profileId: String): Long = store.data.first()[warnedKey(profileId)] ?: 0L
    suspend fun saveWarnedFor(profileId: String, expiresAt: Long) = store.edit { it[warnedKey(profileId)] = expiresAt }
}
