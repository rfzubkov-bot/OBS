package com.wdtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Через какую сеть реально идёт туннель (2.2.18, для статистики мобильного трафика).
 * Приложение исключено из своего VPN, поэтому сеть по умолчанию для его процесса —
 * та, к которой привязаны внешние сокеты туннеля (Wi‑Fi без интернета Android сам
 * заменяет мобильной). Если вдруг видна сеть VPN — берём подтверждённую сеть под ним.
 */
object NetTypeProbe {
    fun current(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return ""
        val active = runCatching { cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } }.getOrNull()
        val caps = if (active != null && !active.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) active else
            runCatching {
                @Suppress("DEPRECATION")
                cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }.firstOrNull {
                    !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }
            }.getOrNull()
        return label(caps?.let {
            when {
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> CELL
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> WIFI
                else -> OTHER
            }
        })
    }

    const val CELL = "cell"
    const val WIFI = "wifi"
    const val OTHER = "other"

    private fun label(t: String?) = t.orEmpty()
}
