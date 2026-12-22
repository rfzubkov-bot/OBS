package com.wdtt.client.servers

/**
 * Адреса в выгружаемых журналах заменяются метками. Один и тот же адрес получает
 * одну метку во всех файлах выгрузки, поэтому журнал по-прежнему разбирается.
 * Частные и служебные IPv4 остаются.
 */
internal class HideAddresses(hosts: Collection<String>) {
    private val ips = HashMap<String, String>()
    private val names = HashMap<String, String>()
    private val known = hosts.map { it.trim().lowercase() }
        .filter { it.contains('.') && !ipv4.matches(it) }
        .distinct()
        .sortedByDescending { it.length }

    @Synchronized
    fun apply(text: String): String {
        var out = duckdns.replace(text) { name(it.value) }
        for (h in known) out = out.replace(h, name(h), ignoreCase = true)
        out = ipv4.replace(out) { m ->
            if (isLocal(m.value)) m.value else ips.getOrPut(m.value) { "<ip${ips.size + 1}>" }
        }
        return ipv6.replace(out) { m -> ips.getOrPut(m.value.lowercase()) { "<ip${ips.size + 1}>" } }
    }

    private fun name(host: String) = names.getOrPut(host.lowercase()) { "<host${names.size + 1}>" }

    private fun isLocal(ip: String): Boolean {
        val p = ip.split('.').map { it.toInt() }
        return p[0] == 10 || p[0] == 127 || p[0] == 0 || p[0] == 255 ||
            (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
            (p[0] == 169 && p[1] == 254)
    }

    private companion object {
        const val OCTET = "(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)"
        val ipv4 = Regex("(?<![\\d.])(?:$OCTET\\.){3}$OCTET(?!\\.?\\d)")
        val duckdns = Regex("(?i)\\b[a-z0-9-]+\\.duckdns\\.org\\b")
        // Полная запись или с «::»; время вида 12:34:56 не подходит.
        val ipv6 = Regex("(?i)(?<![\\w:])(?:(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}|[23][0-9a-f]{3}(?::[0-9a-f]{1,4})*::(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?)(?![\\w:])")
    }
}
