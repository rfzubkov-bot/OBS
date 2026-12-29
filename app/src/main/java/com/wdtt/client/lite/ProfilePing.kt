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

    private const val WARP_TIMEOUT_MS = 40_000L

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
                // 2.2.69: в журнал и то, какой адрес ответил (или что ни один) — строка клиента «[WARP] …».
                var detail = ""
                val ms = runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.firstNotNullOfOrNull { line ->
                            if ("[WARP]" in line) detail = line.substringAfter("[WARP]").trim()
                            warpMs(line)
                        }
                    }
                }.getOrNull()
                killer.cancel()
                RawLog.add("[WARP] Проверка из «Профилей»: ${ms?.let { "$it мс" } ?: "нет ответа"}" + if (detail.isNotEmpty()) " ($detail)" else "")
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
        // 2.2.69: начало и конец опыта в журнал — в 2.2.67 он не оставлял ни строки.
        RawLog.add("[WARP через VK] Опыт начат")
        val started = System.currentTimeMillis()
        val tail = ArrayDeque<String>()
        var results = 0
        var killed = false
        try {
            coroutineScope {
                val killer = launch { delay(WARP_TURN_TIMEOUT_MS); killed = true; process.destroyForcibly() }
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            if (line.startsWith("WARP_TURN ")) {
                                results++
                                RawLog.add("[WARP через VK] " + line.removePrefix("WARP_TURN "))
                            } else if (line.isNotBlank()) {
                                tail.addLast(line.take(200))
                                if (tail.size > 6) tail.removeFirst()
                            }
                        }
                    }
                }
                killer.cancel()
            }
        } finally {
            process.destroyForcibly()
        }
        val code = runCatching { process.waitFor(); process.exitValue() }.getOrNull()
        val secs = (System.currentTimeMillis() - started) / 1000
        RawLog.add(
            "[WARP через VK] Опыт закончен за $secs с" +
                (if (killed) ", остановлен по таймауту" else ", код выхода ${code ?: "?"}") +
                ", итогов $results" +
                if (results == 0 && tail.isNotEmpty()) "; последние строки клиента: " +
                    tail.joinToString(" | ") { it.replace(Regex("""\d{1,3}(\.\d{1,3}){3}"""), "<ip>") } else "",
        )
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
