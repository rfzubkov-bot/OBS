package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import java.net.URI
import java.net.URLDecoder
import java.util.UUID

/**
 * vless:// vmess:// trojan:// ss:// keys (v2rayN / Xray share links). The app only
 * reads what it shows (protocol, server, name); the Go client builds the Xray
 * config from the whole link, which is kept as the profile's (encrypted) password.
 */
object ProxyLinks {
    val SCHEMES = listOf("vless", "vmess", "trojan", "ss", "socks", "socks5", "http", "https", "hysteria2", "hy2", "warp")

    data class Info(val protocol: String, val host: String, val port: Int, val name: String) {
        val title: String get() = when (protocol) {
            "vless" -> "VLESS"
            "vmess" -> "VMess"
            "trojan" -> "Trojan"
            "ss" -> "Shadowsocks"
            "socks", "socks5" -> "SOCKS"
            "http" -> "HTTP"
            "https" -> "HTTPS"
            "hysteria2", "hy2" -> "Hysteria2"
            "warp" -> "WARP"
            else -> protocol.uppercase()
        }
    }

    fun isProxyLink(text: String?): Boolean {
        val t = text?.trim() ?: return false
        val scheme = t.substringBefore("://", "").lowercase()
        // Обычный адрес http(s) — это ссылка на подписку, а не прокси.
        if (scheme == "http" || scheme == "https") return info(t) != null
        return scheme in SCHEMES && t.length > scheme.length + 3
    }

    fun info(link: String): Info? = runCatching {
        val t = link.trim()
        when (t.substringBefore("://").lowercase()) {
            "vmess" -> vmessInfo(t)
            "ss" -> ssInfo(t)
            "socks", "socks5", "hysteria2", "hy2", "http", "https" -> {
                val u = URI(t.substringBefore('#').replace(" ", "%20"))
                val scheme = u.scheme.lowercase()
                // Прокси http(s): обязательно логин, порт и никакого пути.
                if (scheme.startsWith("http") && (u.rawUserInfo == null || u.port <= 0 || u.path.trim('/').isNotEmpty())) return null
                val port = if (u.port > 0) u.port else if (scheme.startsWith("hy")) 443 else return null
                Info(scheme, u.host?.trim('[', ']') ?: return null, port, fragment(t))
            }
            "vless", "trojan", "warp" -> {
                val u = URI(t.substringBefore('#').replace(" ", "%20"))
                val host = u.host?.trim('[', ']') ?: return null
                if (u.port <= 0) return null
                Info(u.scheme.lowercase(), host, u.port, fragment(t))
            }
            else -> null
        }
    }.getOrNull()

    /** A profile for the link, or null when it is not a usable key. */
    fun profile(link: String): ConnectionProfile? {
        val clean = link.trim()
        val i = info(clean) ?: return null
        val name = i.name.ifBlank { "${i.title} ${i.host}" }
        return ConnectionProfile(
            id = UUID.randomUUID().toString(),
            name = name,
            peer = hostPort(i.host, i.port),
            vkHashes = "",
            workersPerHash = 1,
            listenPort = 9000,
            password = clean,
            useGlobalHashes = false,
            kind = ConnectionProfile.KIND_PROXY,
        )
    }

    private fun hostPort(host: String, port: Int) = if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private fun fragment(link: String): String =
        if (!link.contains('#')) "" else runCatching { URLDecoder.decode(link.substringAfter('#'), "UTF-8").trim() }.getOrDefault(link.substringAfter('#').trim())

    private fun b64(s: String): String? = runCatching {
        var x = s.trim().replace('-', '+').replace('_', '/')
        while (x.length % 4 != 0) x += "="
        String(java.util.Base64.getDecoder().decode(x), Charsets.UTF_8)
    }.getOrNull()

    private fun vmessInfo(link: String): Info? {
        val json = org.json.JSONObject(b64(link.removePrefix("vmess://").substringBefore('#')) ?: return null)
        val host = json.optString("add").takeIf { it.isNotBlank() } ?: return null
        val port = json.optString("port").toIntOrNull() ?: json.optInt("port", 0)
        if (port <= 0 || json.optString("id").isBlank()) return null
        return Info("vmess", host, port, json.optString("ps").trim())
    }

    private fun ssInfo(link: String): Info? {
        var rest = link.removePrefix("ss://").substringBefore('#').substringBefore('?').trimEnd('/')
        if (!rest.contains('@')) rest = b64(rest) ?: return null
        val hostPort = rest.substringAfterLast('@')
        val host = hostPort.substringBeforeLast(':').trim('[', ']')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        if (host.isBlank() || port <= 0) return null
        return Info("ss", host, port, fragment(link))
    }
}
