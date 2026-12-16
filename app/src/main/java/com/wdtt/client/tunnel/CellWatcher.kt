package com.wdtt.client

import android.content.Context
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import java.util.concurrent.Executor

/**
 * 2.2.21: смена соты (вышки) или вида сети (LTE ↔ 5G) у мобильной сети. IP при
 * этом часто остаётся прежним — ConnectivityManager молчит, а UDP-потоки через
 * NAT оператора умирают. Сообщаем клиенту CELL_CHANGE: он сразу проверяет потоки
 * и мёртвые переподключает через 7 с, а не через 15 с.
 *
 * Слушатели без разрешений; на старых Android, где нужно READ_PHONE_STATE и его
 * нет, тихо не работает — остаётся проверка самого клиента по тишине потоков.
 */
class CellWatcher(private val context: Context, private val onChange: (String) -> Unit) {
    private val tm = context.getSystemService(TelephonyManager::class.java)
    private var callback: Any? = null
    private var lastService: String? = null
    private var lastDisplay: String? = null

    private fun service(state: ServiceState) {
        val key = state.toString()
        val prev = lastService
        lastService = key
        if (prev != null && prev != key) onChange("сота")
    }

    private fun display(info: TelephonyDisplayInfo) {
        val key = "${info.networkType}/${info.overrideNetworkType}"
        val prev = lastDisplay
        lastDisplay = key
        if (prev != null && prev != key) onChange("вид сети")
    }

    fun start() {
        val tm = tm ?: return
        if (callback != null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.ServiceStateListener, TelephonyCallback.DisplayInfoListener {
                    override fun onServiceStateChanged(serviceState: ServiceState) = service(serviceState)
                    override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) = display(telephonyDisplayInfo)
                }
                tm.registerTelephonyCallback(Executor { it.run() }, cb)
                callback = cb
            } else {
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onServiceStateChanged(serviceState: ServiceState?) {
                        serviceState?.let(::service)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(l, PhoneStateListener.LISTEN_SERVICE_STATE)
                callback = l
            }
        }
    }

    fun stop() {
        val tm = tm ?: return
        val cb = callback ?: return
        callback = null
        lastService = null
        lastDisplay = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb is TelephonyCallback) {
                tm.unregisterTelephonyCallback(cb)
            } else if (cb is PhoneStateListener) {
                @Suppress("DEPRECATION")
                tm.listen(cb, PhoneStateListener.LISTEN_NONE)
            }
        }
    }
}
