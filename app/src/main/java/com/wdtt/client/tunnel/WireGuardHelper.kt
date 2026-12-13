package com.wdtt.client

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

class WireGuardHelper(context: Context) {
    private val appContext = context.applicationContext
    private val backend = (appContext as WdttApplication).getBackend(context)

    private companion object {
        const val EMPTY_WHITELIST_MESSAGE = "В режиме БС выберите хотя бы одно приложение"
        val wgMutex = Mutex()
        var sharedTunnel: WgTunnel? = null
        var disabledByEmptyWhitelist = false
    }

    class WgTunnel : Tunnel {
        override fun getName() = "wdtt"
        override fun onStateChange(newState: Tunnel.State) {}
    }

    enum class WatchdogState {
        UP,
        DOWN,
        DISABLED_BY_EMPTY_WHITELIST
    }

    @Volatile private var lastBypassRaw: String = ""

    suspend fun startTunnel(configString: String) = wgMutex.withLock {
        startTunnelLocked(configString)
    }

    private suspend fun startTunnelLocked(configString: String) = withContext(Dispatchers.IO) {
        try {
            if (VpnService.prepare(appContext) != null) {
                throw IllegalStateException("VPN-разрешение не выдано")
            }

            ensureGoBackendServiceStarted()

            val parsedConfig = Config.parse(ByteArrayInputStream(configString.toByteArray(Charsets.UTF_8)))

            val builder = Interface.Builder()
                .parseAddresses(parsedConfig.`interface`.addresses.joinToString(", ") { it.toString() })
            
            val dnsOverride = runCatching { SettingsStore(appContext).resolveVpnDnsOverride() }.getOrDefault(emptyList())
            if (dnsOverride.isNotEmpty()) {
                builder.parseDnsServers(dnsOverride.joinToString(", "))
                TunnelManager.addNetworkLog("[СЕТЬ] DNS: ${dnsOverride.joinToString(", ")} (выбран в настройках)")
            } else if (parsedConfig.`interface`.dnsServers.isNotEmpty()) {
                builder.parseDnsServers(parsedConfig.`interface`.dnsServers.joinToString(", ") { it.hostAddress ?: "" })
            }
            if (parsedConfig.`interface`.listenPort.isPresent) {
                builder.parseListenPort(parsedConfig.`interface`.listenPort.get().toString())
            }
            if (parsedConfig.`interface`.mtu.isPresent) {
                val serverMtu = parsedConfig.`interface`.mtu.get()
                builder.parseMtu(serverMtu.coerceAtLeast(1280).toString())
            } else {
                builder.parseMtu("1280")
            }
            builder.parsePrivateKey(parsedConfig.`interface`.keyPair.privateKey.toBase64())

            // WDTT and VK calls must stay outside the VPN transport path.
            val settingsStore = SettingsStore(appContext)
            settingsStore.migrateLegacyWhitelistMode()
            if (FORCE_FULL_TUNNEL) {
                Log.w("WG", "FORCE_FULL_TUNNEL: игнорирую фильтр приложений — весь трафик через туннель")
                val transportOnly = setOf(appContext.packageName, "com.vkontakte.android", "com.vk.calls")
                    .filter { it.isInstalledPackage() }
                    .toSet()
                if (transportOnly.isNotEmpty()) {
                    builder.excludeApplications(transportOnly)
                }
            } else {
                val isWhitelist = settingsStore.isWhitelist.first()
                // Separate lists per mode, as the bypass screen keeps them.
                val saved = if (isWhitelist) settingsStore.allowedApps.first() else settingsStore.excludedApps.first()
                val userSelected = saved.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                val transportPackages = setOf(appContext.packageName, "com.vkontakte.android", "com.vk.calls")

                if (isWhitelist) {
                    val installedIncluded = userSelected
                        .filter { it !in transportPackages && it.isInstalledPackage() }
                        .toSet()
                    if (installedIncluded.isEmpty()) {
                        // 2.2.0: раньше VPN не создавался вовсе, а клиент работал вхолостую
                        // (журнал 11.12: всю ночь без VPN). Теперь весь трафик идёт через VPN.
                        TunnelManager.addNetworkLog(
                            "[ПРИЛОЖЕНИЯ] ⚠ «В туннель», но выбранных приложений нет — пускаю через VPN все приложения. Выберите приложения или переключите на «Мимо туннеля»"
                        )
                        val transportOnly = transportPackages.filter { it.isInstalledPackage() }.toSet()
                        if (transportOnly.isNotEmpty()) builder.excludeApplications(transportOnly)
                    } else {
                        builder.includeApplications(installedIncluded)
                    }
                } else {
                    val excluded = transportPackages.toMutableSet()
                    excluded.addAll(userSelected)
                    val installedExcluded = excluded.filter { it.isInstalledPackage() }.toSet()
                    if (installedExcluded.isNotEmpty()) {
                        builder.excludeApplications(installedExcluded)
                    }
                }
            }

            val newInterface = builder.build()

            val peerBuilder = Peer.Builder()
            val firstPeer = parsedConfig.peers.firstOrNull()
                ?: throw IllegalStateException("WireGuard config has no peer")
            firstPeer.let { peer ->
                peerBuilder.parsePublicKey(peer.publicKey.toBase64())
                if (peer.preSharedKey.isPresent) peerBuilder.parsePreSharedKey(peer.preSharedKey.get().toBase64())
                if (peer.endpoint.isPresent) peerBuilder.parseEndpoint(peer.endpoint.get().toString())
                if (peer.persistentKeepalive.isPresent) peerBuilder.parsePersistentKeepalive(peer.persistentKeepalive.get().toString())
            }
            val bypassExcludeCount: Int
            if (FORCE_FULL_TUNNEL) {
                Log.w("WG", "FORCE_FULL_TUNNEL: игнорирую bypass routes — 0.0.0.0/0")
                peerBuilder.parseAllowedIPs("0.0.0.0/0")
                BypassRoutes.noteAppliedAllowedIps("0.0.0.0/0")
                bypassExcludeCount = 0
            } else {
                val bypassRaw = settingsStore.bypassRoutes.first()
                val wgDns = runCatching { parsedConfig.`interface`.dnsServers.mapNotNull { it.hostAddress } }.getOrDefault(emptyList())
                val bypass = BypassRoutes.buildAllowedIps(bypassRaw, appContext, dnsIps = wgDns)
                lastBypassRaw = bypassRaw
                if (BlockedOnly.applied) {
                    TunnelManager.addNetworkLog("[МАРШРУТ] Только заблокированное: ${bypass.excludeCount} сетей через туннель, остальное напрямую")
                } else if (bypass.excludeCount > 0) {
                    TunnelManager.addNetworkLog("[ОБХОД] Мимо туннеля: ${bypass.excludeCount} сетей, маршрутов VPN: ${bypass.allowedIps.count { it == ',' } + 1}")
                }
                if (bypass.unresolved.isNotEmpty()) {
                    Log.w("WG", "Bypass unresolved: ${bypass.unresolved.joinToString()}")
                }
                if (bypass.truncated) {
                    Log.w("WG", "Bypass AllowedIPs truncated (excludes=${bypass.excludeCount})")
                }
                peerBuilder.parseAllowedIPs(bypass.allowedIps)
                BypassRoutes.noteAppliedAllowedIps(bypass.allowedIps)
                bypassExcludeCount = bypass.excludeCount
            }

            var finalConfig = Config.Builder()
                .setInterface(newInterface)
                .addPeer(peerBuilder.build())
                .build()

            disabledByEmptyWhitelist = false
            stopSharedTunnel("previous tunnel before restart")
            val nextTunnel = WgTunnel()
            try {
                setTunnelUpWithRetry(nextTunnel, finalConfig)
            } catch (e: Exception) {
                // Binder ~1MB: слишком длинный AllowedIPs после вычитания → полный туннель.
                if (bypassExcludeCount > 0 && e.isTransactionTooLarge()) {
                    // First without the built-in Russian list (the user's own sites stay),
                    // then the whole traffic through the tunnel.
                    val userOnly = BypassRoutes.buildAllowedIps(lastBypassRaw, appContext, includeBuiltIn = false)
                    Log.w("WG", "Bypass AllowedIPs too large for Binder, retrying without the built-in list (${userOnly.excludeCount} excludes)")
                    TunnelManager.addNetworkLog("[ОБХОД] Телефон не принял столько маршрутов — список российских сервисов на этом устройстве не применён")
                    val fallbackPeer = Peer.Builder()
                    firstPeer.let { peer ->
                        fallbackPeer.parsePublicKey(peer.publicKey.toBase64())
                        if (peer.preSharedKey.isPresent) fallbackPeer.parsePreSharedKey(peer.preSharedKey.get().toBase64())
                        if (peer.endpoint.isPresent) fallbackPeer.parseEndpoint(peer.endpoint.get().toString())
                        if (peer.persistentKeepalive.isPresent) {
                            fallbackPeer.parsePersistentKeepalive(peer.persistentKeepalive.get().toString())
                        }
                    }
                    fallbackPeer.parseAllowedIPs(userOnly.allowedIps)
                    BypassRoutes.noteAppliedAllowedIps(userOnly.allowedIps)
                    finalConfig = Config.Builder()
                        .setInterface(newInterface)
                        .addPeer(fallbackPeer.build())
                        .build()
                    try {
                        setTunnelUpWithRetry(nextTunnel, finalConfig)
                    } catch (e2: Exception) {
                        if (!e2.isTransactionTooLarge()) throw e2
                        Log.w("WG", "Still too large, falling back to 0.0.0.0/0")
                        val full = Peer.Builder()
                        firstPeer.let { peer ->
                            full.parsePublicKey(peer.publicKey.toBase64())
                            if (peer.preSharedKey.isPresent) full.parsePreSharedKey(peer.preSharedKey.get().toBase64())
                            if (peer.endpoint.isPresent) full.parseEndpoint(peer.endpoint.get().toString())
                            if (peer.persistentKeepalive.isPresent) full.parsePersistentKeepalive(peer.persistentKeepalive.get().toString())
                        }
                        full.parseAllowedIPs("0.0.0.0/0")
                        BypassRoutes.noteAppliedAllowedIps("0.0.0.0/0")
                        setTunnelUpWithRetry(nextTunnel, Config.Builder().setInterface(newInterface).addPeer(full.build()).build())
                    }
                } else {
                    throw e
                }
            }
            sharedTunnel = nextTunnel
            BypassRoutes.startAutoRefresh(TunnelManager.scope, appContext) {
                TunnelManager.addNetworkLog("[ОБХОД] IP доменов изменились — обновляю маршруты VPN")
                TunnelManager.reloadWireGuard()
            }
            Log.d("WG", "WireGuard tunnel started successfully")
        } catch (e: Exception) {
            if (e.isEmptyWhitelistFailure()) {
                throw e
            }
            val detailed = "WireGuard start failed: ${e.readableMessage()}; ${configString.describeWireGuardConfig()}"
            Log.e("WG", detailed)
            e.printStackTrace()
            throw IllegalStateException(detailed, e)
        }
    }

    suspend fun reloadTunnel() = wgMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val configFlow = TunnelManager.config.first() ?: return@withContext
                startTunnelLocked(configFlow)
                Log.d("WG", "WireGuard tunnel reloaded for new exceptions")
            } catch (e: Exception) {
                if (e.isEmptyWhitelistFailure()) {
                    stopSharedTunnel("empty whitelist")
                    disabledByEmptyWhitelist = true
                    Log.d("WG", "WireGuard tunnel disabled for empty whitelist")
                } else {
                    Log.e("WG", "Failed to reload WireGuard: ${e.readableMessage()}")
                }
            }
        }
    }

    suspend fun watchdogState(): WatchdogState = wgMutex.withLock {
        when {
            disabledByEmptyWhitelist -> WatchdogState.DISABLED_BY_EMPTY_WHITELIST
            isSharedTunnelUpLocked() -> WatchdogState.UP
            else -> WatchdogState.DOWN
        }
    }

    suspend fun stopTunnel() = wgMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                BypassRoutes.stopAutoRefresh()
                sharedTunnel?.let {
                    backend.setState(it, Tunnel.State.DOWN, null)
                    sharedTunnel = null
                    Log.d("WG", "WireGuard tunnel stopped")
                }
                disabledByEmptyWhitelist = false
            } catch (e: Exception) {
                Log.e("WG", "Failed to stop WireGuard: ${e.readableMessage()}")
            }
        }
    }

    private suspend fun ensureGoBackendServiceStarted() {
        withContext(Dispatchers.Main) {
            runCatching {
                val intent = Intent(appContext, GoBackend.VpnService::class.java)
                appContext.startService(intent)
            }.onFailure {
                Log.w("WG", "GoBackend service warmup failed: ${it.readableMessage()}")
            }
        }
        delay(300)
    }

    private suspend fun stopSharedTunnel(reason: String) {
        sharedTunnel?.let { existingTunnel ->
            try {
                backend.setState(existingTunnel, Tunnel.State.DOWN, null)
            } catch (e: Exception) {
                Log.w("WG", "Failed to stop tunnel for $reason: ${e.readableMessage()}")
            }
            sharedTunnel = null
            delay(150)
        }
    }

    private suspend fun setTunnelUpWithRetry(nextTunnel: WgTunnel, finalConfig: Config) {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                backend.setState(nextTunnel, Tunnel.State.UP, finalConfig)
                return
            } catch (e: Exception) {
                lastError = e
                Log.w("WG", "WireGuard UP attempt ${attempt + 1}/3 failed: ${e.readableMessage()}")
                runCatching { backend.setState(nextTunnel, Tunnel.State.DOWN, null) }
                ensureGoBackendServiceStarted()
                delay(250L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("WireGuard UP failed")
    }

    private fun Throwable.readableMessage(): String {
        val text = message ?: localizedMessage
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }

    private fun Throwable.isEmptyWhitelistFailure(): Boolean {
        return message?.contains(EMPTY_WHITELIST_MESSAGE) == true
    }

    private fun Throwable.isTransactionTooLarge(): Boolean {
        var cur: Throwable? = this
        while (cur != null) {
            if (cur is android.os.TransactionTooLargeException) return true
            if (cur.message?.contains("TransactionTooLargeException", ignoreCase = true) == true) return true
            cur = cur.cause
        }
        return false
    }

    private fun isSharedTunnelUpLocked(): Boolean {
        val current = sharedTunnel ?: return false
        return try {
            backend.getState(current) == Tunnel.State.UP
        } catch (e: Exception) {
            false
        }
    }

    private fun String.isInstalledPackage(): Boolean {
        return runCatching {
            appContext.packageManager.getPackageInfo(this, 0)
            true
        }.getOrDefault(false)
    }

    private fun String.describeWireGuardConfig(): String {
        val lines = lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val hasInterface = lines.any { it.equals("[Interface]", ignoreCase = true) }
        val hasPeer = lines.any { it.equals("[Peer]", ignoreCase = true) }
        val hasPrivateKey = lines.any { it.startsWith("PrivateKey", ignoreCase = true) }
        val hasPublicKey = lines.any { it.startsWith("PublicKey", ignoreCase = true) }
        val hasAddress = lines.any { it.startsWith("Address", ignoreCase = true) }
        val endpoint = lines.firstOrNull { it.startsWith("Endpoint", ignoreCase = true) }
            ?.substringAfter("=", "")
            ?.trim()
            ?.take(80)
            ?: "none"
        return "config lines=${lines.size}, interface=$hasInterface, peer=$hasPeer, privateKey=$hasPrivateKey, publicKey=$hasPublicKey, address=$hasAddress, endpoint=$endpoint"
    }
}
