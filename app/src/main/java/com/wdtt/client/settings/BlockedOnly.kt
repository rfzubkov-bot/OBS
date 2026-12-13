package com.wdtt.client

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Режим «Через туннель только заблокированное» (2.2.12, идея из ghostlane).
 *
 * Через туннель идут только сети из assets/blocked_ipv4.txt (Re:filter, свёрнуто до ~3200
 * сетей), DNS и внутренние адреса сервера; всё остальное — напрямую, мимо медленного VK.
 * При белых списках «напрямую» почти ничего не открывается, поэтому тогда — всё через
 * туннель, а когда белые списки сняты — снова только заблокированное.
 */
object BlockedOnly {
    private const val ASSET = "blocked_ipv4.txt"

    /** Внутренние сети туннеля (обычная установка и отдельная рядом с другим WDTT). */
    private val TUNNEL_NETS = listOf("10.66.0.0/16", "10.67.0.0/16")

    @Volatile private var cache: List<String>? = null

    /** Режим сейчас в маршрутах (последняя сборка маршрутов шла по нему). */
    @Volatile var applied = false
        internal set

    fun cidrs(context: Context): List<String> = cache ?: context.applicationContext.assets.open(ASSET)
        .bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && '/' in it }.toList()
        }.also { cache = it }

    /** Нужен ли режим при этой настройке и этом состоянии сети. */
    internal fun wanted(enabled: Boolean, status: WhitelistProbe.Status): Boolean =
        enabled && status != WhitelistProbe.Status.WHITELIST

    fun enabled(context: Context): Boolean =
        runCatching { runBlocking(Dispatchers.IO) { SettingsStore(context.applicationContext).blockedOnly.first() } }
            .getOrDefault(false)

    fun wantedNow(context: Context): Boolean = wanted(enabled(context), WhitelistProbe.status.value)

    /** Маршруты VPN в режиме: заблокированное + DNS + сети туннеля. */
    internal fun allowedIps(blocked: List<String>, dnsIps: List<String>): String {
        val dns = dnsIps.map { it.trim() }.filter { SettingsStore.parseIpv4List(it).isNotEmpty() }.map { "$it/32" }
        return (blocked + dns + TUNNEL_NETS).distinct().joinToString(",")
    }

    /**
     * Белые списки появились или сняты: если маршруты теперь не те, перестроить их.
     * WireGuard меняет маршруты на лету; RAW-туннелю нужен новый TUN — переподключение.
     */
    fun onWhitelistChanged(context: Context) {
        if (!TunnelManager.running.value) return
        val want = wantedNow(context)
        if (want == applied) return
        val why = if (want) "белые списки сняты — снова только заблокированное через туннель"
        else "белые списки — весь трафик через туннель"
        TunnelManager.addNetworkLog("[МАРШРУТ] $why")
        if (TunnelManager.isRawTunModeActive()) TunnelManager.reconnectAll("маршруты: $why")
        else TunnelManager.reloadWireGuard()
    }
}
