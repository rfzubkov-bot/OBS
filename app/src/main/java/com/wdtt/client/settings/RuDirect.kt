package com.wdtt.client

import android.content.Context
import android.util.Log
import com.wdtt.client.lite.AppUpdate
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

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

    /** 3.0.7: списки, которые приложение само подтягивает с GitHub раз в сутки. */
    private val SOURCES = listOf(
        "https://raw.githubusercontent.com/itdoginfo/allow-domains/main/Russia/outside-raw.lst",
        "https://raw.githubusercontent.com/hxehex/russia-mobile-internet-whitelist/main/whitelist.txt",
    )
    private const val REMOTE_FILE = "ru_direct_remote.txt"
    private const val REMOTE_MAX = 2000
    private val DOMAIN = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+$")

    /** Чужой список не должен увести заблокированное мимо туннеля. */
    private val NEVER_DIRECT = listOf(
        "youtube.com", "youtu.be", "googlevideo.com", "ytimg.com", "google.com", "instagram.com",
        "cdninstagram.com", "facebook.com", "fbcdn.net", "whatsapp.com", "whatsapp.net", "telegram.org",
        "t.me", "tiktok.com", "tiktokcdn.com", "twitter.com", "x.com", "discord.com", "discord.gg",
    )

    internal fun parse(text: String): List<String> =
        text.lineSequence().map { it.substringBefore('#').trim().lowercase() }
            .filter { d -> DOMAIN.matches(d) && d.any { it.isLetter() } }
            .filter { d -> NEVER_DIRECT.none { d == it || d.endsWith(".$it") } }
            .distinct().take(REMOTE_MAX).toList()

    fun domains(context: Context): List<String> {
        val bundled = context.assets.open(ASSET).bufferedReader().useLines { lines ->
            lines.map { it.substringBefore('#').trim().lowercase() }.filter { it.isNotEmpty() }.toList()
        }
        val remote = runCatching { parse(File(context.filesDir, REMOTE_FILE).readText()) }.getOrDefault(emptyList())
        return (bundled + remote).distinct()
    }

    /** Свежие списки: через туннель, если он поднят, иначе напрямую. Не вышло — остаётся прежний. */
    private fun download(context: Context) {
        val file = File(context.filesDir, REMOTE_FILE)
        if (System.currentTimeMillis() - file.lastModified() < CACHE_TTL_MS) return
        val (host, port) = AppUpdate.TUNNEL_PROXY.split(':')
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port.toInt()))
        val parts = SOURCES.map { url ->
            listOf(proxy, Proxy.NO_PROXY).firstNotNullOfOrNull { via ->
                runCatching {
                    val conn = URL(url).openConnection(via) as HttpURLConnection
                    conn.connectTimeout = 6_000
                    conn.readTimeout = 10_000
                    try {
                        check(conn.responseCode == 200)
                        conn.inputStream.bufferedReader().readText().takeIf { it.length < 500_000 }
                    } finally {
                        conn.disconnect()
                    }
                }.getOrNull()
            }
        }
        // Только целиком: с половиной списка часть сайтов вернулась бы в туннель.
        if (parts.any { it == null }) return
        val list = parse(parts.joinToString("\n"))
        if (list.isEmpty()) return
        file.writeText(list.joinToString("\n"))
        TunnelManager.addNetworkLog("[ОБХОД] Список российских сайтов обновлён: ${domains(context).size}")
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
                runCatching { download(app) }.onFailure { Log.w(TAG, "list update failed: ${it.message}") }
                val fresh = resolve(app, store.resolveGoDnsArg())
                if (fresh.isEmpty()) return@launch
                val changed = memory?.second != fresh
                memory = System.currentTimeMillis() to fresh
                writeCache(app, memory!!.first, fresh)
                if (changed && TunnelManager.running.value) {
                    TunnelManager.addNetworkLog("[ОБХОД] Список российских сервисов готов (${fresh.size} сетей) — обновляю маршруты VPN")
                    TunnelManager.applyBypass()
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
