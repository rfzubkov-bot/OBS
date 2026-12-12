package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import com.wdtt.client.PeerAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Response time of a profile's server: TCP connect time, the best of two tries.
 * VLESS/VMess/Trojan/SS keys — their own port; WDTT keys — the server's API port
 * (the main WDTT port is UDP). DNS is resolved before timing. The app's own
 * sockets are outside the VPN, so this measures the direct path.
 */
object ProfilePing {
    const val TIMEOUT_MS = 3000

    suspend fun measure(profile: ConnectionProfile): Long? = withContext(Dispatchers.IO) {
        val host = PeerAddress.host(profile.peer).trim('[', ']')
        if (host.isBlank()) return@withContext null
        val port = if (profile.isProxy) PeerAddress.port(profile.peer) ?: return@withContext null
        else ProfileStatusClient.apiPortFor(profile.peer)
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return@withContext null
        var best: Long? = null
        repeat(2) {
            val started = System.nanoTime()
            val ok = runCatching {
                Socket().use { s -> s.connect(InetSocketAddress(address, port), TIMEOUT_MS) }
            }.isSuccess
            if (ok) {
                val ms = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
                best = minOf(best ?: ms, ms)
            }
        }
        best
    }

    /** Every profile at once (8 in parallel); id → ms, or null when it did not answer. */
    suspend fun measureAll(profiles: List<ConnectionProfile>, onEach: (String, Long?) -> Unit): Map<String, Long?> = coroutineScope {
        val gate = Semaphore(8)
        profiles.map { p ->
            async {
                val ms = gate.withPermit { measure(p) }
                withContext(Dispatchers.Main) { onEach(p.id, ms) }
                p.id to ms
            }
        }.awaitAll().toMap()
    }
}
