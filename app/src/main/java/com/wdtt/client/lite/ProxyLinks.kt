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
    val SCHEMES = listOf("vless", "vmess", "trojan", "ss", "warp")

    data class Info(val protocol: String, val host: String, val port: Int, val name: String) {
        val title: String get() = when (protocol) {
            "vless" -> "VLESS"
            "vmess" -> "VMess"
            "trojan" -> "Trojan"
            "ss" -> "Shadowsocks"
            "warp" -> "WARP"
            else -> protocol.uppercase()
        }
    }

    fun isProxyLink(text: String?): Boolean {
        val t = text?.trim() ?: return false
        val scheme = t.substringBefore("://", "").lowercase()
        return scheme in SCHEMES && t.length > scheme.length + 3
    }

    fun info(link: String): Info? = runCatching {
        val t = link.trim()
        when (t.substringBefore("://").lowercase()) {
            "vmess" -> vmessInfo(t)
            "ss" -> ssInfo(t)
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
        if (!link.contains('#')) "" else runCatching { URLDecoder.decode(link.substringAfter('#'), "UTF-8").trim() }.getOrDefault("")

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
