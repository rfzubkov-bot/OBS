package com.wdtt.client.lite

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 2.2.63: Wi‑Fi подключён, но интернета нет и мимо VPN, а Android на мобильную не переходит
 * (отчёт S942B 28.12: 12 минут без связи). Держим мобильную сеть сами (requestNetwork) и ведём
 * через неё туннель: клиент получает её handle (-net-handle) и привязывает к ней сокеты,
 * приложение — свои запросы (bindProcessToNetwork). Раз в минуту проверяем Wi‑Fi: ожил — назад.
 */
object CellFallback {
    private const val REQUEST_TIMEOUT_MS = 15_000
    private const val WIFI_CHECK_MS = 60_000L
    private const val NOTICE_GAP_MS = 10 * 60_000L

    /** handle мобильной сети для клиента; 0 — сеть по умолчанию. */
    @Volatile var handle: Long = 0L
        private set

    private var callback: ConnectivityManager.NetworkCallback? = null
    private var wifi: Network? = null
    private var watch: Job? = null
    @Volatile private var lastNoticeMs = 0L

    val active: Boolean get() = handle != 0L

    internal fun shouldTry(onWifi: Boolean, hasCellular: Boolean, dataEnabled: Boolean, already: Boolean): Boolean =
        onWifi && hasCellular && dataEnabled && !already

    /** Из [AutoSwitch]: туннель стоит, и интернета нет даже мимо VPN. */
    @Synchronized
    fun onNoInternet(context: Context) {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val net = cm.activeNetwork
        val onWifi = net != null && cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        if (!onWifi || callback != null) return
        val tm = app.getSystemService(TelephonyManager::class.java)
        val hasCell = tm != null && tm.simState == TelephonyManager.SIM_STATE_READY
        val dataOn = runCatching { tm?.isDataEnabled == true }.getOrDefault(true)
        if (!shouldTry(onWifi, hasCell, dataOn, callback != null)) {
            notice("[СЕТЬ] Wi‑Fi подключён, но интернета нет, а мобильные данные выключены — выключите Wi‑Fi или включите мобильные данные")
            return
        }
        wifi = net
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (handle != 0L) return
                handle = network.networkHandle
                runCatching { cm.bindProcessToNetwork(network) }
                TunnelManager.addNetworkLog("[СЕТЬ] Wi‑Fi подключён, но интернета нет — веду туннель через мобильную сеть")
                TunnelManager.restartTransport("Wi‑Fi без интернета → мобильная", force = true)
                watchWifi(app, cm)
            }

            override fun onUnavailable() {
                notice("[СЕТЬ] Wi‑Fi без интернета, а мобильная сеть не поднялась — выключите Wi‑Fi")
                release(app, restart = false)
            }

            override fun onLost(network: Network) {
                if (network.networkHandle == handle) {
                    TunnelManager.addNetworkLog("[СЕТЬ] Мобильная сеть пропала — снова сеть по умолчанию")
                    release(app, restart = true)
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        if (runCatching { cm.requestNetwork(request, cb, REQUEST_TIMEOUT_MS) }.isSuccess) {
            callback = cb
            NetCallbackStats.registered("cell")
            TunnelManager.addNetworkLog("[СЕТЬ] Wi‑Fi без интернета — запрашиваю мобильную сеть")
        }
    }

    private fun watchWifi(app: Context, cm: ConnectivityManager) {
        watch?.cancel()
        watch = TunnelManager.scope.launch {
            while (isActive && handle != 0L) {
                delay(WIFI_CHECK_MS)
                val w = wifi
                val wifiAlive = w != null && cm.getNetworkCapabilities(w) != null
                if (!wifiAlive) {
                    // Wi‑Fi отключился: мобильная и так станет сетью по умолчанию.
                    release(app, restart = false)
                    return@launch
                }
                if (InternetCheck.direct(network = w)) {
                    TunnelManager.addNetworkLog("[СЕТЬ] На Wi‑Fi снова есть интернет — возвращаю туннель на Wi‑Fi")
                    release(app, restart = true)
                    return@launch
                }
            }
        }
    }

    /** Остановка туннеля или конец обхода. */
    @Synchronized
    fun release(context: Context, restart: Boolean) {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        val hadHandle = handle != 0L
        handle = 0L
        wifi = null
        callback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) }; NetCallbackStats.unregistered("cell") }
        callback = null
        if (hadHandle) runCatching { cm?.bindProcessToNetwork(null) }
        val w = watch
        watch = null
        if (restart && hadHandle && TunnelManager.running.value) {
            TunnelManager.restartTransport("возврат с мобильной сети", force = true)
        }
        w?.cancel()
    }

    private fun notice(text: String) {
        val now = System.currentTimeMillis()
        if (now - lastNoticeMs < NOTICE_GAP_MS) return
        lastNoticeMs = now
        TunnelManager.addNetworkLog(text)
    }
}
