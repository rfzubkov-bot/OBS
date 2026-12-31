package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.MainActivity
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelControl
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Connect / disconnect for the home screen. Lite always runs the RAW tunnel. */
object TunnelActions {

    enum class Problem { NoProfile, NoCallLink }

    fun problemText(problem: Problem): String = when (problem) {
        Problem.NoProfile -> "Профиль не выбран."
        Problem.NoCallLink -> "Для подключения нужна ссылка на звонок VK."
    }

    /** Applies the active profile, RAW mode and power. Returns why it cannot connect, or null. */
    suspend fun prepareActive(context: Context): Problem? {
        val settings = SettingsStore(context)
        val profileId = settings.currentProfileId.first()
        val profile = if (profileId.isBlank()) null else ProfilesStore(context).getProfileOnce(profileId)
        if (profile == null) return Problem.NoProfile
        // VLESS / VMess / Trojan / Shadowsocks: no VK call, no WDTT server API.
        if (profile.isProxy) {
            val store = ProfilesStore(context)
            val carrier = store.bridgeVia(profileId).first().takeIf { it.isNotBlank() }
                ?.let { store.getProfileOnce(it) }?.takeIf { !it.isProxy }
            if (carrier == null) {
                settings.saveProxyBridgeLink("")
                prepareSettings(context, profileId)
                return null
            }
            // Bridge VLESS↔WDTT: the carrier's settings (server, password, VK call), the
            // key's link aside; the Go client runs WDTT and sends the key through it.
            runCatching { kotlinx.coroutines.withTimeoutOrNull(6000) { refreshSubscription(context, carrier.id) } }
            prepareSettings(context, carrier.id)
            // VK Teams создаёт свой звонок в движке — хеш/ссылка не нужны.
            val carrierTeamsMode = SettingsStore.needsNoCallLink(settings.vkAuthMode.first())
            if (!carrierTeamsMode && settings.vkHashes.first().isBlank()) {
                if (!createCallLink(context, carrier.id).isSuccess) {
                    settings.saveCurrentProfile(profile.id, profile.name)
                    return Problem.NoCallLink
                }
                prepareSettings(context, carrier.id)
            }
            // The phone's VPN interface comes as in RAW mode; the WDTT server is reached
            // on its main port (WireGuard config), so the "RAW" port is the main one.
            val mainPort = com.wdtt.client.PeerAddress.port(carrier.peer) ?: 56000
            settings.saveConnectionMode(SettingsStore.CONNECTION_MODE_RAWTUN)
            settings.saveManualPortsEnabled(true)
            settings.saveServerDtlsPort(mainPort)
            settings.saveServerRawPort(mainPort)
            settings.saveProxyBridgeLink(profile.password)
            settings.saveCurrentProfile(profile.id, profile.name) // the key stays the active profile
            return null
        }
        settings.saveProxyBridgeLink("")
        // The server may hold a newer VK call link for the key (the owner recreated
        // the call): take it before connecting. Best effort, the server may be unreachable.
        runCatching { kotlinx.coroutines.withTimeoutOrNull(6000) { refreshSubscription(context, profileId) } }
        prepareSettings(context, profileId)
        // Режим VK Teams создаёт свой звонок в движке — хеш/ссылка не нужны. В других
        // режимах без хеша туннель молча встаёт; при входе в аккаунт VK ссылка создаётся.
        val teamsMode = SettingsStore.needsNoCallLink(settings.vkAuthMode.first())
        if (!teamsMode && settings.vkHashes.first().isBlank()) {
            if (!createCallLink(context, profileId).isSuccess) return Problem.NoCallLink
            prepareSettings(context, profileId)
        }
        return null
    }

    fun connect(activity: MainActivity, onProblem: (Problem) -> Unit) {
        val appContext = activity.applicationContext
        TunnelManager.scope.launch {
            val problem = prepareActive(appContext)
            if (problem != null) {
                withContext(Dispatchers.Main) { onProblem(problem) }
                return@launch
            }
            withContext(Dispatchers.Main) {
                TunnelManager.beginConnecting()
                activity.prepareVpnThen { TunnelControl.startFromSavedSettings(appContext, prepared = true) }
            }
            val profileId = SettingsStore(appContext).currentProfileId.first()
            refreshSubscription(appContext, profileId)
        }
    }

    fun disconnect(context: Context) = TunnelControl.stop(context.applicationContext, "кнопка в приложении")

    /** Copies the profile into the engine settings with the chosen power and RAW mode. */
    private suspend fun prepareSettings(context: Context, profileId: String) {
        val settings = SettingsStore(context)
        val store = ProfilesStore(context)
        store.applyProfile(context, profileId)
        val profile = store.getProfileOnce(profileId)
        // OBS keys are classic WDTT (WireGuard over TURN); the rest run the RAW tunnel.
        val obs = profile?.isObs == true
        val lite = LiteSettings(context)
        // A server without RAW (seen as "no RAW config"): WireGuard for a day.
        val noRaw = obs && lite.noRawUntil(profileId) > System.currentTimeMillis()
        val rawSetting = lite.obsRaw.first()
        val raw = !obs || (rawSetting && !noRaw)
        // 2.2.66: в журнал — почему ключ OBS идёт через WireGuard (журналы «Нидерланды» 29.12:
        // HONOR все запуски в старом режиме, причина по журналу не видна).
        if (!raw) RawLog.add(
            "[RAW] Профиль идёт через WireGuard: " +
                if (!rawSetting) "режим RAW выключен в настройках"
                else "сервер недавно не прислал настройки RAW — повтор RAW после ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(lite.noRawUntil(profileId)))}",
        )
        // 3.0.8: прокси для своей сети идёт через WireGuard внутри клиента, только для ключей ОБС.
        val lan = obs && lite.lanProxy.first()
        if (lan) {
            settings.saveSocksAuthEnabled(true)
            if (settings.socksUsername.first().isBlank()) settings.saveSocksUsername("obs")
            if (settings.socksPassword.first().isBlank()) settings.saveSocksPassword(newProxyPassword())
        }
        settings.saveConnectionMode(
            when {
                lan -> SettingsStore.CONNECTION_MODE_SOCKS
                raw -> SettingsStore.CONNECTION_MODE_RAWTUN
                else -> SettingsStore.CONNECTION_MODE_VPN
            },
        )
        // Ports from the key itself: raw= / direct= when the link has them; otherwise
        // OBS servers have RAW three above the main port (56000 → 56003, a separate
        // install 57000 → 57003) and direct two above.
        val dtls = com.wdtt.client.PeerAddress.port(profile?.peer.orEmpty())
        val base = dtls ?: 56000
        val rawPort = profile?.rawPort?.takeIf { it > 0 } ?: if (obs && dtls != null) dtls + 3 else 0
        val directPort = profile?.directPort?.takeIf { it > 0 } ?: 0
        if (rawPort > 0 || directPort > 0) {
            settings.saveManualPortsEnabled(true)
            settings.saveServerDtlsPort(base)
            settings.saveServerRawPort(if (rawPort > 0) rawPort else base + 3)
            settings.saveServerDirectPort(if (directPort > 0) directPort else base + 2)
        } else {
            settings.saveManualPortsEnabled(false)
        }
        AutoPower.apply(context)
        settings.saveWorkersPerHash(AutoPower.workers(LiteSettings(context)))
    }

    private fun newProxyPassword(): String {
        val abc = "abcdefghjkmnpqrstuvwxyz23456789"
        val rnd = java.security.SecureRandom()
        return String(CharArray(12) { abc[rnd.nextInt(abc.length)] })
    }

    /**
     * Creates a VK call through the signed-in account and saves its link into the
     * profile. Fails when there is no VK session or VK refuses.
     */
    suspend fun createCallLink(context: Context, profileId: String): Result<String> {
        val signedIn = withContext(Dispatchers.Main) { com.wdtt.client.vkauth.VkSession.hasSessionCookie() }
        if (!signedIn) return Result.failure(IllegalStateException("Вход в аккаунт VK не выполнен."))
        val result = com.wdtt.client.servers.ServerActions.newCallHash(context)
        result.onSuccess { hash ->
            RawLog.add("[VK] call link created for the profile")
            saveCallLink(context, profileId, "https://vk.com/call/join/$hash")
        }.onFailure { RawLog.add("[VK] call link not created: ${it.message}") }
        return result
    }

    /** Saves the VK call link (or hash) into the profile and re-applies it if active. */
    suspend fun saveCallLink(context: Context, profileId: String, link: String) {
        val store = ProfilesStore(context)
        val profile = store.getProfileOnce(profileId) ?: return
        val clean = link.split(Regex("[,\\s]+"))
            .map { com.wdtt.client.stripVkUrlStatic(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(",")
        store.saveProfile(profile.copy(vkHashes = clean, useGlobalHashes = clean.isBlank()))
        if (SettingsStore(context).currentProfileId.first() == profileId) store.applyProfile(context, profileId)
    }

    /** Best effort: the server may be unreachable before the tunnel is up. */
    suspend fun refreshSubscription(context: Context, profileId: String) {
        val profile = ProfilesStore(context).getProfileOnce(profileId) ?: return
        if (profile.isProxy) return // not a WDTT server: no status API
        ProfileStatusClient.fetch(context, profile.peer, profile.password, onRejected = {
            LiteSettings(context).markKeyRejected(profileId)
        })?.let {
            val lite = LiteSettings(context)
            lite.saveSubscription(profileId, it)
            syncProfileName(context, profile, it.label, lite)
            if (it.vkHash.isBlank()) return@let
            // Calls from the server and calls added by hand live together: the server list
            // replaces only what the server gave before, hand-added hashes stay.
            fun split(s: String) = s.split(Regex("[,\\s]+")).map { h -> com.wdtt.client.stripVkUrlStatic(h).trim() }.filter { h -> h.isNotEmpty() }
            val fromServer = split(it.vkHash)
            val current = split(profile.vkHashes)
            val previousServer = lite.serverHashes(profileId).toSet()
            val merged = mergeCallHashes(fromServer, current, previousServer)
            val manual = merged.filter { h -> h !in fromServer }
            lite.saveServerHashes(profileId, fromServer)
            if (merged != current) {
                RawLog.add("[VK] profile calls: ${fromServer.size} from the server, ${manual.size} added by hand")
                saveCallLink(context, profileId, merged.joinToString(","))
            }
        }
    }
}

/**
 * Names an OBS key profile after the client name the server owner gave it, and follows
 * later renames. A name the user typed is kept: only the automatic names of a key
 * («OBS», «OBS · …», «OBS <ip>») or the name taken from the server last time change.
 */
private suspend fun syncProfileName(
    context: Context,
    profile: com.wdtt.client.ConnectionProfile,
    label: String,
    lite: LiteSettings,
) {
    val name = label.trim()
    if (name.isEmpty() || profile.kind != com.wdtt.client.ConnectionProfile.KIND_OBS) return
    // The owner's own key keeps the server title («OBS · <server>»).
    if (name == com.wdtt.client.servers.ServerActions.OWN_KEY_LABEL) return
    val current = profile.name.trim()
    if (current == name) {
        lite.saveServerName(profile.id, name)
        return
    }
    if (!isAutomaticKeyName(current, lite.serverName(profile.id))) return
    ProfilesStore(context).saveProfile(profile.copy(name = name))
    lite.saveServerName(profile.id, name)
    RawLog.add("[KEY] profile renamed after the client name on the server")
}

internal fun isAutomaticKeyName(current: String, lastServerName: String): Boolean =
    current.isEmpty() || current == "OBS" || current.startsWith("OBS ") ||
        current == "ОБС" || current.startsWith("ОБС · ") || current.startsWith("ОБС ") ||
        (lastServerName.isNotEmpty() && current == lastServerName)

/**
 * Profile calls after a status check: the server list first, then hashes added by hand
 * (in the profile, not given by the server before). A call the server dropped goes away.
 */
internal fun mergeCallHashes(fromServer: List<String>, current: List<String>, previousServer: Set<String>): List<String> {
    val manual = current.filter { it !in previousServer && it !in fromServer }
    return (fromServer + manual).distinct().take(com.wdtt.client.SettingsStore.MAX_VK_HASHES)
}
