package com.wdtt.client.tunnel

/**
 * Подпись сети под VPN из подтверждённых сетей (имя, свойства). 2.2.60: пока есть Wi‑Fi или
 * кабель, мобильная сеть не учитывается: проверка белых списков поднимает её раз в 10 минут,
 * и каждый раз это считалось новой сетью и перезапускало соединение (журнал 27.12).
 */
internal fun underlyingFingerprint(networks: List<Pair<String, String>>): String {
    val fixed = networks.filter { (_, caps) -> caps.startsWith("wifi") || caps.startsWith("eth") }
    return fixed.ifEmpty { networks }.map { (name, caps) -> "$name:$caps" }.sorted().joinToString("|")
}
