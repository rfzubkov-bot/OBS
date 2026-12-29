package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.PeerAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * WARP answers only its own client, so libclient.so does a real handshake and pings
 * inside the tunnel. Not for a connected WARP profile: a second session with the
 * same key would take over the working one.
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

    private const val WARP_TIMEOUT_MS = 25_000L

    internal fun warpMs(line: String): Long? =
        Regex("""^WARP_PING (\d+)$""").find(line.trim())?.groupValues?.get(1)?.toLong()?.takeIf { it > 0 }

    private suspend fun measureWarp(context: Context, link: String): Long? = withContext(Dispatchers.IO) {
        val libs = context.applicationInfo.nativeLibraryDir
        val process = runCatching {
            ProcessBuilder("$libs/libclient.so", "-warp-ping", "-proxy-link", link.trim())
                .directory(context.filesDir)
                .redirectErrorStream(true)
                .apply { environment()["LD_LIBRARY_PATH"] = libs }
                .start()
        }.getOrNull() ?: return@withContext null
        try {
            coroutineScope {
                // Чтение не прерывается по таймауту: завершаем процесс, и оно закончится само.
                val killer = launch { delay(WARP_TIMEOUT_MS); process.destroyForcibly() }
                val ms = runCatching {
                    process.inputStream.bufferedReader().useLines { lines -> lines.firstNotNullOfOrNull(::warpMs) }
                }.getOrNull()
                killer.cancel()
                RawLog.add("[WARP] Проверка из «Профилей»: ${ms?.let { "$it мс" } ?: "нет ответа"}")
                ms
            }
        } finally {
            process.destroyForcibly()
        }
    }

    private const val WARP_TURN_TIMEOUT_MS = 90_000L

    /**
     * 2.2.67, опыт: WARP через relay VK Teams (UDP и TCP до TURN), пинги внутри туннеля
     * 28–1240 байт. Только журнал: строки «WARP_TURN …» → «[WARP через VK]». Не чаще раза
     * в 10 минут — каждый запуск регистрирует гостя VK Teams.
     */
    @Volatile private var warpTurnAt = 0L
    private val experimentScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    private suspend fun warpTurnExperiment(context: Context, link: String) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (now - warpTurnAt < 10 * 60_000L) return@withContext
        warpTurnAt = now
        val libs = context.applicationInfo.nativeLibraryDir
        val process = runCatching {
            ProcessBuilder("$libs/libclient.so", "-warp-turn-probe", "-proxy-link", link.trim())
                .directory(context.filesDir)
                .redirectErrorStream(true)
                .apply { environment()["LD_LIBRARY_PATH"] = libs }
                .start()
        }.getOrNull() ?: return@withContext
        try {
            coroutineScope {
                val killer = launch { delay(WARP_TURN_TIMEOUT_MS); process.destroyForcibly() }
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.filter { it.startsWith("WARP_TURN ") }
                            .forEach { RawLog.add("[WARP через VK] " + it.removePrefix("WARP_TURN ")) }
                    }
                }
                killer.cancel()
            }
        } finally {
            process.destroyForcibly()
        }
    }

    /** Every profile at once (8 in parallel); id → ms, or null when it did not answer. */
    suspend fun measureAll(context: Context, profiles: List<ConnectionProfile>, onEach: (String, Long?) -> Unit): Map<String, Long?> = coroutineScope {
        val gate = Semaphore(8)
        // Опыт идёт рядом с пингом и не задерживает результат на экране.
        profiles.firstOrNull { it.isWarp }?.let { w -> experimentScope.launch { runCatching { warpTurnExperiment(context.applicationContext, w.password) } } }
        profiles.map { p ->
            async {
                val ms = gate.withPermit { if (p.isWarp) measureWarp(context, p.password) else measure(p) }
                withContext(Dispatchers.Main) { onEach(p.id, ms) }
                p.id to ms
            }
        }.awaitAll().toMap()
    }
}
