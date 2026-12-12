package com.wdtt.client

import android.content.Context
import android.util.Log

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

/**
 * Built-in list of Russian services (assets/ru_direct.txt) that always go around the
 * tunnel: banks, Gosuslugi, marketplaces, VK, Yandex and so on. Many of them refuse
 * foreign IPs, and they need no VPN anyway.
 *
 * Routing is by IP: each domain and its www. are resolved, and the whole /24 around
 * every address is excluded, so neighbouring servers of the same service (api., static.)
 * usually go direct too. Resolving ~600 domains takes a few seconds, so the result is
 * kept on disk for a day; a connection uses the saved networks at once.
 */
object RuDirect {
    private const val TAG = "RuDirect"
    private const val ASSET = "ru_direct.txt"
    private const val CACHE_FILE = "ru_direct_cache_v2.txt"
    private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L
    private const val PARALLEL = 32

    @Volatile private var memory: Pair<Long, List<Ipv4Cidr>>? = null

    fun domains(context: Context): List<String> =
        context.assets.open(ASSET).bufferedReader().useLines { lines ->
            lines.map { it.substringBefore('#').trim().lowercase() }.filter { it.isNotEmpty() }.toList()
        }

    /** Networks to exclude from the tunnel; empty when the switch is off. Blocking. */
    fun cidrs(context: Context): List<Ipv4Cidr> {
        val app = context.applicationContext
        val store = SettingsStore(app)
        val enabled = runBlocking(Dispatchers.IO) { store.ruDirect.first() }
        if (!enabled) return emptyList()
        val now = System.currentTimeMillis()
        memory?.let { (at, list) -> if (now - at < CACHE_TTL_MS && list.isNotEmpty()) return list }
        readCache(app)?.let { (at, list) ->
            if (now - at < CACHE_TTL_MS && list.isNotEmpty()) {
                memory = at to list
                return list
            }
        }
        // Not resolved yet today: connect right away with what was saved before (or
        // without the list) and resolve in the background; the tunnel picks it up then.
        refreshInBackground(app)
        return readCache(app)?.second.orEmpty()
    }

    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)

    fun refreshInBackground(context: Context) {
        val app = context.applicationContext
        if (!refreshing.compareAndSet(false, true)) return
        TunnelManager.scope.launch(Dispatchers.IO) {
            try {
                val store = SettingsStore(app)
                if (!store.ruDirect.first()) return@launch
                val fresh = resolve(app, store.resolveGoDnsArg())
                if (fresh.isEmpty()) return@launch
                val changed = memory?.second != fresh
                memory = System.currentTimeMillis() to fresh
                writeCache(app, memory!!.first, fresh)
                if (changed && TunnelManager.running.value) {
                    TunnelManager.addNetworkLog("[ОБХОД] Список российских сервисов готов (${fresh.size} сетей) — обновляю маршруты VPN")
                    TunnelManager.reloadWireGuard()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "background resolve failed: ${e.message}")
            } finally {
                refreshing.set(false)
            }
        }
    }

    /** Forget the saved result: the next connection resolves again. */
    fun clearCache(context: Context) {
        memory = null
        runCatching { File(context.filesDir, CACHE_FILE).delete() }
    }

    private fun resolve(context: Context, goDnsArg: String): List<Ipv4Cidr> {
        val hosts = domains(context).flatMap { listOf(it, "www.$it") }
        val found = runBlocking(Dispatchers.IO) {
            coroutineScope {
                val gate = Semaphore(PARALLEL)
                hosts.map { host ->
                    async {
                        gate.withPermit {
                            runCatching { AppDnsResolver.lookupAForBypass(goDnsArg, host, timeoutMs = 2000) }.getOrDefault(emptySet())
                        }
                    }
                }.awaitAll()
            }
        }
        val nets = sortedSetOf<Long>()
        for (set in found) for (c in set) {
            val first = c.network ushr 24
            if (first == 0L || first == 127L) continue // 0.0.0.0/8, loopback: stub answers
            nets.add(c.network and 0xFFFF_FF00L)
        }
        Log.i(TAG, "resolved ${hosts.size} hosts → ${nets.size} /24 networks")
        return nets.map { Ipv4Cidr(it, 24) }
    }

    private fun readCache(context: Context): Pair<Long, List<Ipv4Cidr>>? = runCatching {
        val lines = File(context.filesDir, CACHE_FILE).readLines()
        val at = lines.firstOrNull()?.toLongOrNull() ?: return null
        at to lines.drop(1).mapNotNull { it.toLongOrNull()?.let { n -> Ipv4Cidr(n, 24) } }
    }.getOrNull()

    private fun writeCache(context: Context, at: Long, list: List<Ipv4Cidr>) {
        runCatching {
            val f = File(context.filesDir, CACHE_FILE)
            val tmp = File(context.filesDir, "$CACHE_FILE.tmp")
            tmp.writeText(buildString {
                appendLine(at)
                list.forEach { appendLine(it.network) }
            })
            tmp.renameTo(f)
        }
    }
}
