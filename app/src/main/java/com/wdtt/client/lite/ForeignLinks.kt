package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import com.wdtt.client.PeerAddress
import java.net.URLDecoder
import java.util.UUID

/**
 * Keys from other WDTT apps:
 *  - WDTT Plus: wdtt://connect?v=1&host=…&dtls=…&wg=…&local=…&password=…&hashes=…&name=…
 *    and the classic wdtt://host:dtls:wg:local:password:hashes;
 *  - RtpTun: rtptun://config?…, qrtptun://config?…, ptvb://config?…, wdtt://config?…
 *    (peer, pass, hashes, workers, port, name), ptvb://host:dtls:wg:local:pass:hashes,
 *    and its «protected» key: Base64 of host|port|pass|hashes|name|country|workers|expires
 *    XOR-ed with the app's fixed key.
 * A subscription is any number of such lines, as text or as Base64 of the text.
 * All of them are classic WDTT servers (WireGuard), so the keys become OBS keys.
 */
object ForeignLinks {
    private const val RTPTUN_XOR_KEY = "rtptun_secure_shield_key_2026"
    private val SCHEMES = listOf("wdtt", "qwdtt", "rtptun", "qrtptun", "ptvb")

    /** Every key found in [text], line by line; Base64 of the whole text is tried too. */
    fun parseAll(text: String): List<ConnectionProfile> {
        val direct = parseLines(text)
        if (direct.isNotEmpty()) return direct
        val decoded = decodeBase64(text.trim())?.takeIf { it.any { c -> c == ':' || c == '\n' } } ?: return emptyList()
        return parseLines(decoded)
    }

    /**
     * Name of a v2ray-style subscription: "#profile-title: base64:…" (or plain text)
     * among the header lines, in the text itself or in its Base64. Null — none.
     */
    fun subscriptionTitle(text: String): String? {
        val plain = if (text.contains("://") || text.contains("#profile-title")) text else decodeBase64(text.trim()) ?: return null
        val raw = plain.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("#profile-title:", ignoreCase = true) }
            ?.substringAfter(':')?.trim() ?: return null
        return decodeTitle(raw)
    }

    /** "base64:0J7R…" → text; anything else as is. */
    fun decodeTitle(raw: String): String? {
        val v = raw.trim()
        val out = if (v.startsWith("base64:", ignoreCase = true)) decodeBase64(v.substringAfter(':')) else v
        return out?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun parseLines(text: String): List<ConnectionProfile> =
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { parseLine(it) }.toList()

    fun parseLine(raw: String): ConnectionProfile? {
        // vless:// vmess:// trojan:// ss:// keys (also inside a sentence).
        run {
            val t = raw.trim()
            val start = ProxyLinks.SCHEMES.mapNotNull { sc ->
                Regex("(?i)(^|[^a-z])($sc://)").find(t)?.groups?.get(2)?.range?.first
            }.minOrNull()
            if (start != null) {
                // 4.0.0: строка целиком ключ — всё после # это его название, пробелы в нём не конец ссылки.
                val whole = start == 0 && t.contains('#') && ' ' !in t.substringBefore('#')
                val link = if (whole) t else t.substring(start).substringBefore(' ').trimEnd('.', ',', ';', ')', ']', '»', '"', '\'')
                ProxyLinks.profile(link)?.let { return it }
            }
        }
        var line = raw.trim().trimEnd('.', ',', ';', ')', ']', '}', '»', '"', '\'')
        // Take the link out of a sentence («Ваш ключ: wdtt://…»).
        SCHEMES.map { "$it:" }.mapNotNull { s -> line.indexOf(s, ignoreCase = true).takeIf { it >= 0 } }.minOrNull()?.let { start ->
            line = line.substring(start).substringBefore(' ')
        }
        var fragmentName: String? = null
        if (line.contains('#')) {
            fragmentName = runCatching { URLDecoder.decode(line.substringAfter('#'), "UTF-8").trim() }.getOrNull()?.takeIf { it.isNotBlank() }
            line = line.substringBefore('#')
        }
        val scheme = line.substringBefore(':').lowercase()
        if (scheme !in SCHEMES) return parseRtptunBlob(line)
        val rest = line.substringAfter(':').removePrefix("//")
        return when {
            scheme == "wdtt" && rest.startsWith("connect?", true) -> parseWdttPlus(rest.substringAfter('?'), fragmentName)
            rest.startsWith("config?", true) -> parseConfigQuery(scheme, rest.substringAfter('?'), fragmentName)
            else -> parseColon(rest, fragmentName)
        }
    }

    private fun query(q: String): Map<String, String> = q.split('&').mapNotNull { t ->
        val i = t.indexOf('=')
        if (i <= 0) null else dec(t.substring(0, i)) to dec(t.substring(i + 1))
    }.toMap()

    private fun dec(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun hashes(s: String) = s.split(Regex("[,\\s]+"))
        .map { com.wdtt.client.stripVkUrlStatic(it).trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString(",")

    private fun obsProfile(name: String, host: String, port: Int, password: String, hashList: String, local: Int = 9000, workers: Int = 9) =
        ConnectionProfile(
            id = UUID.randomUUID().toString(),
            name = name,
            peer = "$host:$port",
            vkHashes = hashes(hashList),
            workersPerHash = workers,
            listenPort = local,
            password = password,
            useGlobalHashes = false,
            kind = ConnectionProfile.KIND_OBS,
        )

    /** WDTT Plus: wdtt://connect?v=1&host=&dtls=&wg=&local=&password=&hashes=&name=&max_workers= */
    private fun parseWdttPlus(q: String, fragmentName: String?): ConnectionProfile? {
        val v = query(q)
        val host = v["host"]?.trim().orEmpty()
        val dtls = v["dtls"]?.toIntOrNull() ?: 56000
        val password = v["password"].orEmpty()
        if (host.isBlank() || password.isBlank()) return null
        val name = fragmentName ?: v["name"]?.takeIf { it.isNotBlank() } ?: "WDTT Plus $host"
        return obsProfile(name, host, dtls, password, v["hashes"].orEmpty(), v["local"]?.toIntOrNull() ?: 9000)
    }

    /** RtpTun and friends: <scheme>://config?peer=&pass=&hashes=&workers=&port=&name= */
    private fun parseConfigQuery(scheme: String, q: String, fragmentName: String?): ConnectionProfile? {
        val v = query(q)
        val peerRaw = v["peer"]?.trim().orEmpty()
        if (peerRaw.isBlank()) return null
        val dtlsParam = (v["dtls_port"] ?: v["server_port"])?.toIntOrNull()
        val peer = PeerAddress.ensurePort(peerRaw, dtlsParam ?: 56000)
        val host = PeerAddress.host(peer)
        val port = PeerAddress.port(peer) ?: 56000
        val password = v["pass"] ?: v["password"] ?: ""
        if (password.isBlank()) return null
        val name = fragmentName ?: v["name"]?.takeIf { it.isNotBlank() } ?: "${scheme.uppercase()} $host"
        return obsProfile(name, host, port, password, v["hashes"] ?: v["vkHashes"] ?: "", v["port"]?.toIntOrNull() ?: 9000)
    }

    /** host:dtls:wg:local:password:hashes (wdtt://, ptvb://, rtptun://). */
    private fun parseColon(rest: String, fragmentName: String?): ConnectionProfile? {
        val parts = rest.split(':')
        if (parts.size < 5) return null
        val host = parts[0].trim()
        val dtls = parts[1].toIntOrNull() ?: return null
        val local = parts.getOrNull(3)?.toIntOrNull() ?: 9000
        val password = parts[4]
        if (host.isBlank() || password.isBlank()) return null
        return obsProfile(fragmentName ?: "ОБС $host", host, dtls, password, parts.drop(5).joinToString(":"), local)
    }

    /** RtpTun «protected» key. */
    private fun parseRtptunBlob(line: String): ConnectionProfile? {
        if (line.length < 12 || !line.matches(Regex("^[A-Za-z0-9+/=_-]+$"))) return null
        val bytes = runCatching { java.util.Base64.getMimeDecoder().decode(line.replace('-', '+').replace('_', '/')) }.getOrNull() ?: return null
        val key = RTPTUN_XOR_KEY.toByteArray(Charsets.UTF_8)
        val raw = String(ByteArray(bytes.size) { i -> (bytes[i].toInt() xor key[i % key.size].toInt()).toByte() }, Charsets.UTF_8).trim()
        val parts = raw.split('|')
        if (parts.size < 3) return null
        val host = parts[0].trim()
        val port = parts[1].trim().toIntOrNull() ?: return null
        val password = parts[2].trim()
        // A real key: a host name or address and a printable password.
        if (!host.matches(Regex("^[A-Za-z0-9.:\\[\\]-]+$")) || password.isBlank() || password.any { it.code < 32 }) return null
        val name = parts.getOrNull(4)?.trim()?.takeIf { it.isNotBlank() } ?: "RtpTun $host"
        return obsProfile(name, host, port, password, parts.getOrNull(3).orEmpty())
    }

    private fun decodeBase64(s: String): String? {
        if (s.isEmpty() || !s.replace("\n", "").replace("\r", "").matches(Regex("^[A-Za-z0-9+/=_-]+$"))) return null
        return runCatching {
            String(java.util.Base64.getMimeDecoder().decode(s.replace('-', '+').replace('_', '/')), Charsets.UTF_8)
        }.getOrNull()
    }
}
