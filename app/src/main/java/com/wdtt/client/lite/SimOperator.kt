package com.wdtt.client.lite

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager

/**
 * Оператор SIM-карты (2.1.9, идея из RtpTun) и его DNS.
 *
 * На мобильной сети DNS оператора отвечает и при белых списках: это его собственные
 * серверы. Основной запасной DNS по-прежнему берётся у самой сети (NetworkDns), а
 * известные адреса оператора добавляются за ним — на случай, если сеть адресов не
 * сообщила или они не отвечают. Только мобильная сеть: на Wi‑Fi DNS даёт роутер.
 * Без запросов наружу и без разрешений: имя и код сети отдаёт TelephonyManager.
 */
object SimOperator {
    data class Operator(val id: String, val title: String, val dns: List<String>)

    private val MTS = Operator("mts", "МТС", listOf("212.188.4.10", "195.34.32.116", "213.87.0.1", "213.87.1.1"))
    private val BEELINE = Operator("beeline", "Билайн", listOf("194.67.2.114", "194.67.1.154", "85.249.22.248", "85.249.22.249"))
    private val MEGAFON = Operator("megafon", "МегаФон", listOf("83.169.217.22", "195.208.4.1"))
    private val TELE2 = Operator("tele2", "Т2 (Tele2)", listOf("176.59.62.126", "176.59.62.125"))
    private val SBER = Operator("sbermobile", "СберМобайл", listOf("176.59.31.182", "176.59.31.183", "176.59.62.125", "176.59.62.126"))
    private val VOLNA = Operator("volna", "Волна", listOf("80.245.112.23", "195.208.4.1", "194.147.49.16"))

    /** По названию и коду сети (MCC 250 — Россия). Название важнее: у виртуальных операторов чужой код. */
    fun fromSim(name: String, mccMnc: String): Operator? {
        val n = name.lowercase()
        when {
            "сбер" in n || "sber" in n -> return SBER
            "волна" in n || "volna" in n -> return VOLNA
            "мтс" in n || "mts" in n -> return MTS
            "билайн" in n || "beeline" in n || "vimpelcom" in n -> return BEELINE
            "мегафон" in n || "megafon" in n || "yota" in n || "йота" in n -> return MEGAFON
            "tele2" in n || "теле2" in n || n.trim() == "t2" || n.trim() == "т2" -> return TELE2
        }
        if (!mccMnc.startsWith("250") || mccMnc.length < 5) return null
        return when (mccMnc.substring(3)) {
            "01" -> MTS
            "02", "11" -> MEGAFON
            "99", "28" -> BEELINE
            "20" -> TELE2
            "50" -> SBER
            "60" -> VOLNA
            else -> null
        }
    }

    /**
     * Имя оператора для людей (3.0.1): SIM мобильного интернета, известный оператор —
     * по названию и коду сети, иначе имя SIM или сети, иначе код «250-01». Пусто — SIM нет.
     */
    fun displayName(context: Context): String = runCatching {
        detect(context)?.let { return@runCatching it.title }
        val base = context.applicationContext.getSystemService(TelephonyManager::class.java) ?: return@runCatching ""
        val dataSub = android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
        val tm = if (dataSub != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            runCatching { base.createForSubscriptionId(dataSub) }.getOrDefault(base)
        } else base
        val name = listOf(tm.simOperatorName, tm.networkOperatorName, base.networkOperatorName)
            .map { it.orEmpty().trim() }.firstOrNull { it.isNotEmpty() }
        if (name != null) return@runCatching name
        val code = tm.simOperator?.takeIf { it.length >= 5 } ?: tm.networkOperator.orEmpty()
        if (code.length >= 5) "код сети ${code.take(3)}-${code.substring(3)}" else ""
    }.getOrDefault("")

    fun detect(context: Context): Operator? = runCatching {
        val base = context.applicationContext.getSystemService(TelephonyManager::class.java) ?: return null
        // SIM мобильного интернета (2.2.1): на двух SIM «по умолчанию» может быть другая.
        val dataSub = android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
        val tm = if (dataSub != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            runCatching { base.createForSubscriptionId(dataSub) }.getOrDefault(base)
        } else base
        val name = listOf(tm.simOperatorName, tm.networkOperatorName).joinToString(" ") { it.orEmpty() }
        val code = tm.simOperator?.takeIf { it.isNotBlank() } ?: tm.networkOperator.orEmpty()
        fromSim(name, code)
    }.getOrNull()

    /** Трафик приложения идёт через мобильную сеть (не Wi‑Fi). */
    fun onCellular(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = com.wdtt.client.NetworkDns.underlyingNetwork(cm) ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    /** DNS сети и, на мобильной сети, известные DNS оператора за ними (без повторов). */
    fun withOperatorDns(networkDns: List<String>, operator: Operator?): List<String> =
        if (operator == null) networkDns else (networkDns + operator.dns).distinct()
}
