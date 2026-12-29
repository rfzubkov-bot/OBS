package com.wdtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import com.wdtt.client.lite.RawLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL

/**
 * Белые списки оператора: сеть «глушат», открыты только разрешённые сайты (VK,
 * Яндекс…), остальной интернет недоступен. OBS в такой сети работает через VK,
 * а пользователю показываем, что сейчас именно этот режим.
 *
 * Проверка идёт по реальной сети, мимо VPN (приложение исключено из VPN, запросы
 * привязываются к физической сети): сайт из белого списка отвечает, а открытый
 * интернет — нет. Пока туннель работает, раз в 2 минуты (с выключенным экраном —
 * раз в 5) и сразу после смены сети: 5 коротких HTTPS-запросов, без фоновой
 * работы, когда туннель выключен.
 *
 * На Wi‑Fi (2.1.9) смотрим и мобильную сеть: приложение на время берёт её у системы
 * (requestNetwork), проверяет через неё и отпускает — так видно, включил ли оператор
 * белые списки, пока телефон дома. Только при включённом экране и не чаще раза в
 * 10 минут; без мобильных данных ничего не показываем. Результат — в [mobile],
 * а [status] остаётся состоянием текущей сети (на нём решает автопереключение).
 */
object WhitelistProbe {

    enum class Status { UNKNOWN, OPEN, WHITELIST }

    private val _status = MutableStateFlow(Status.UNKNOWN)
    val status: StateFlow<Status> = _status

    /** Мобильная сеть, проверенная с Wi‑Fi; UNKNOWN — не на Wi‑Fi или не проверяли. */
    private val _mobile = MutableStateFlow(Status.UNKNOWN)
    val mobile: StateFlow<Status> = _mobile
    @Volatile var onWifi = false
        private set
    private var mobileCheckedAtMs = 0L
    private const val MOBILE_INTERVAL_MS = 10 * 60_000L

    /** Что показать: на Wi‑Fi — мобильную сеть, если её проверили, иначе текущую. */
    fun shown(): Status = if (onWifi) _mobile.value else _status.value

    /** Подпись для заголовка уведомления и виджета; null — нечего сказать. */
    fun shownLabel(): String? = when (shown()) {
        Status.WHITELIST -> if (onWifi) "белые списки в моб. сети" else "белые списки"
        Status.OPEN -> if (onWifi) "моб. сеть без белых списков" else "без белых списков"
        Status.UNKNOWN -> null
    }

    private const val TIMEOUT_MS = 4000
    private const val INTERVAL_MS = 120_000L
    /** Мобильная сеть при включённом экране (2.2.11, как в qWDTT 1.4.3): раз в минуту. */
    private const val INTERVAL_CELL_SCREEN_ON_MS = 60_000L
    private const val INTERVAL_SCREEN_OFF_MS = 300_000L
    /**
     * Режим «только заблокированное» (2.2.12): обычные сайты идут мимо туннеля и при
     * появлении белых списков перестают открываться, а VPN их не видит. Поэтому
     * проверяем чаще — переход на «всё через туннель» за ~30–40 с.
     */
    private const val INTERVAL_BLOCKED_ONLY_MS = 30_000L
    private const val INTERVAL_BLOCKED_ONLY_SCREEN_OFF_MS = 90_000L
    /** Повторная проверка вскоре после первого подозрения: один сбой — ещё не белые списки. */
    private const val CONFIRM_DELAY_MS = 5_000L
    /** Во время телефонного звонка проверка ждёт его конца, заглядывая раз в столько. */
    private const val CALL_POLL_MS = 5_000L

    /**
     * Телефонный звонок останавливает мобильные данные, а ближайший сервис из белого
     * списка при этом иногда ещё отвечает — со стороны это неотличимо от белых списков.
     * Поэтому во время звонка (и пока система держит данные приостановленными) не проверяем.
     */
    internal fun callBlocksProbe(audioMode: Int, dataSuspended: Boolean): Boolean =
        dataSuspended || audioMode == android.media.AudioManager.MODE_IN_CALL ||
            audioMode == android.media.AudioManager.MODE_RINGTONE ||
            audioMode == android.media.AudioManager.MODE_CALL_SCREENING

    private fun inCall(context: Context): Boolean {
        val mode = runCatching { context.getSystemService(android.media.AudioManager::class.java)?.mode }.getOrNull()
            ?: android.media.AudioManager.MODE_NORMAL
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val suspended = runCatching {
            val net = cm?.let { NetworkDns.underlyingNetwork(it) }
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        }.getOrDefault(false)
        return callBlocksProbe(mode, suspended)
    }

    /** Сайты, которые остаются в белых списках операторов. */
    private val ALLOWED = listOf("https://vk.com/", "https://ya.ru/")
    /** Открытый интернет: хоть один должен отвечать в обычной сети. */
    private val OPEN = listOf(
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
        "https://www.apple.com/library/test/success.html",
    )

    /** Подробности последней проверки — для карточки «Белые списки» на главном экране. */
    data class Details(
        val status: Status,
        /** «мобильная», «Wi‑Fi» или «мобильная (проверена с Wi‑Fi)». */
        val network: String,
        val operator: String,
        val available: List<String>,
        val unavailable: List<String>,
        val checkedAtMs: Long,
    )

    private val _details = MutableStateFlow<Details?>(null)
    val details: StateFlow<Details?> = _details

    /** Сервис для людей по адресу проверки. */
    internal fun serviceName(url: String): String = when {
        "vk.com" in url -> "VK"
        "ya.ru" in url -> "Яндекс"
        "gstatic.com" in url -> "Google"
        "cloudflare.com" in url -> "Cloudflare"
        "apple.com" in url -> "Apple"
        else -> url.removePrefix("https://").substringBefore('/')
    }

    @Volatile private var lastHits: Map<String, Boolean> = emptyMap()

    private fun operatorName(context: Context): String = runCatching {
        context.getSystemService(android.telephony.TelephonyManager::class.java)?.networkOperatorName
    }.getOrNull().orEmpty().trim()

    private fun recordDetails(context: Context, status: Status, network: String, hits: Map<String, Boolean> = lastHits) {
        if (status == Status.UNKNOWN) return
        _details.value = Details(
            status = status,
            network = network,
            operator = com.wdtt.client.lite.SimOperator.displayName(context),
            available = hits.filterValues { it }.keys.map(::serviceName).distinct(),
            unavailable = hits.filterValues { !it }.keys.map(::serviceName).distinct(),
            checkedAtMs = System.currentTimeMillis(),
        )
    }

    private var job: Job? = null
    private lateinit var appContext: Context
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    fun start(context: Context, scope: CoroutineScope) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        appContext = app
        job = scope.launch(Dispatchers.IO) {
            var suspected = false
            // 2.2.64: одна сорвавшаяся проверка не делает значок серым (qWDTT-Client issue #2).
            var unknownOnce = false
            var mobileUnknownOnce = false
            var callLogged = false
            delay(5_000)
            while (isActive) {
                if (inCall(app)) {
                    if (!callLogged) RawLog.add("[СЕТЬ] Идёт звонок — проверка белых списков ждёт его конца")
                    callLogged = true
                    delay(CALL_POLL_MS)
                    continue
                }
                callLogged = false
                val raw = probe(app)
                val rawHits = lastHits
                // Звонок начался посреди проверки — её ответ не в счёт, спросим после звонка.
                if (raw == Status.WHITELIST && inCall(app)) continue
                if (onWifi && isScreenOn(app) && System.currentTimeMillis() - mobileCheckedAtMs >= MOBILE_INTERVAL_MS) {
                    mobileCheckedAtMs = System.currentTimeMillis()
                    val cell = probeCellular(app)
                    val settled = settle(_mobile.value, cell, pendingWhitelist = false, pendingUnknown = mobileUnknownOnce)
                    mobileUnknownOnce = cell == Status.UNKNOWN && settled == null
                    if (settled == null) {
                        // Повтор через CONFIRM_DELAY_MS, а не через 10 минут.
                        mobileCheckedAtMs = System.currentTimeMillis() - MOBILE_INTERVAL_MS + CONFIRM_DELAY_MS
                    } else {
                        publishMobile(app, settled)
                        recordDetails(app, settled, "мобильная (проверена с Wi‑Fi)")
                    }
                } else if (!onWifi && _mobile.value != Status.UNKNOWN) {
                    _mobile.value = Status.UNKNOWN
                }
                val next = settle(_status.value, raw, pendingWhitelist = suspected, pendingUnknown = unknownOnce)
                suspected = raw == Status.WHITELIST && next == null
                unknownOnce = raw == Status.UNKNOWN && next == null
                if (next != null) publish(app, next)
                if (next != null && !onWifi) recordDetails(app, next, "мобильная", rawHits)
                else if (next != null && _mobile.value == Status.UNKNOWN) recordDetails(app, next, "Wi‑Fi", rawHits)
                val wait = when {
                    suspected || unknownOnce || mobileUnknownOnce -> CONFIRM_DELAY_MS
                    BlockedOnly.applied && isScreenOn(app) -> INTERVAL_BLOCKED_ONLY_MS
                    BlockedOnly.applied -> INTERVAL_BLOCKED_ONLY_SCREEN_OFF_MS
                    isScreenOn(app) && !onWifi -> INTERVAL_CELL_SCREEN_ON_MS
                    isScreenOn(app) -> INTERVAL_MS
                    else -> INTERVAL_SCREEN_OFF_MS
                }
                withTimeoutOrNull(wait) { kicks.receive() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        kicks.tryReceive()
        _status.value = Status.UNKNOWN
        _mobile.value = Status.UNKNOWN
        _details.value = null
        mobileCheckedAtMs = 0L
        onWifi = false
        if (::appContext.isInitialized) TunnelWidgetProvider.refresh(appContext)
    }

    /** Сеть сменилась: проверить заново, не дожидаясь интервала. */
    fun kick() {
        if (job?.isActive == true) kicks.trySend(Unit)
    }

    @Volatile private var lastSuspectMs = 0L
    private const val SUSPECT_MIN_GAP_MS = 60_000L

    internal fun suspectAllowed(lastMs: Long, nowMs: Long): Boolean = nowMs - lastMs >= SUSPECT_MIN_GAP_MS

    /**
     * Признак белых списков со стороны туннеля (прямой путь до сервера пропал): внеочередная
     * проверка, не чаще раза в минуту. Решает по-прежнему сама проверка (с подтверждением).
     */
    fun suspect(reason: String) {
        if (job?.isActive != true || _status.value == Status.WHITELIST) return
        val now = System.currentTimeMillis()
        if (!suspectAllowed(lastSuspectMs, now)) return
        lastSuspectMs = now
        RawLog.add("[СЕТЬ] $reason — проверяю белые списки сейчас")
        kicks.trySend(Unit)
    }

    private fun publish(context: Context, next: Status) {
        val prev = _status.value
        if (prev == next) return
        _status.value = next
        // Виджет показывает оба состояния; уведомление обновится со следующей статистикой.
        TunnelWidgetProvider.refresh(context)
        when {
            next == Status.WHITELIST ->
                RawLog.add("[СЕТЬ] Оператор включил белые списки: открыт только VK и разрешённые сайты, OBS работает через VK")
            prev == Status.WHITELIST ->
                RawLog.add("[СЕТЬ] Белые списки сняты: интернет снова открыт")
        }
        // «Только заблокированное»: при белых списках — всё через туннель, без них — снова только заблокированное.
        if (next == Status.WHITELIST || prev == Status.WHITELIST) {
            runCatching { BlockedOnly.onWhitelistChanged(context) }
            // Прямой путь до сервера: при белых списках выключен, после снятия — снова пробуем.
            runCatching { TunnelManager.noteWhitelist(next == Status.WHITELIST) }
        }
    }

    /**
     * Что показать после проверки; null — пока не менять, перепроверить через CONFIRM_DELAY_MS.
     * Белые списки — только со второго подтверждения; «неизвестно» вместо уже известного
     * состояния — только после второй неудачи подряд (один сбой сети не делает значок серым).
     */
    internal fun settle(current: Status, raw: Status, pendingWhitelist: Boolean, pendingUnknown: Boolean): Status? = when (raw) {
        Status.WHITELIST -> if (pendingWhitelist) Status.WHITELIST else null
        Status.UNKNOWN -> if (current != Status.UNKNOWN && !pendingUnknown) null else Status.UNKNOWN
        else -> raw
    }

    private fun publishMobile(context: Context, next: Status) {
        val prev = _mobile.value
        if (prev == next) return
        _mobile.value = next
        TunnelWidgetProvider.refresh(context)
        when (next) {
            Status.WHITELIST -> RawLog.add("[СЕТЬ] Мобильная сеть (проверка с Wi‑Fi): у оператора белые списки")
            Status.OPEN -> RawLog.add("[СЕТЬ] Мобильная сеть (проверка с Wi‑Fi): белых списков нет")
            Status.UNKNOWN -> if (prev != Status.UNKNOWN) RawLog.add("[СЕТЬ] Мобильная сеть недоступна с Wi‑Fi (мобильные данные выключены?)")
        }
    }

    private suspend fun probe(context: Context): Status = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext Status.UNKNOWN
        val network = NetworkDns.underlyingNetwork(cm) ?: return@withContext Status.UNKNOWN
        val caps = cm.getNetworkCapabilities(network)
        onWifi = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        probeOn(network)
    }

    /** Мобильная сеть на время проверки: просим у системы, проверяем, отпускаем. */
    private suspend fun probeCellular(context: Context): Status = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext Status.UNKNOWN
        val request = android.net.NetworkRequest.Builder()
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val got = kotlinx.coroutines.CompletableDeferred<android.net.Network?>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { got.complete(network) }
            override fun onUnavailable() { got.complete(null) }
        }
        val asked = runCatching { cm.requestNetwork(request, callback, 10_000) }.isSuccess
        if (!asked) return@withContext Status.UNKNOWN
        com.wdtt.client.lite.NetCallbackStats.registered("whitelist")
        try {
            val network = withTimeoutOrNull(11_000) { got.await() } ?: return@withContext Status.UNKNOWN
            probeOn(network)
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
            com.wdtt.client.lite.NetCallbackStats.unregistered("whitelist")
        }
    }

    private suspend fun probeOn(network: android.net.Network): Status = withContext(Dispatchers.IO) {
        coroutineScope {
            val allowed = ALLOWED.map { url -> async { reachable(network, url) } }
            val open = OPEN.map { url -> async { reachable(network, url) } }
            val openRes = open.awaitAll()
            val allowedRes = allowed.awaitAll()
            lastHits = (ALLOWED.zip(allowedRes) + OPEN.zip(openRes)).toMap()
            val openOk = openRes.any { it }
            val allowedOk = allowedRes.any { it }
            when {
                openOk -> Status.OPEN
                allowedOk -> Status.WHITELIST
                // Не открывается ничего — сети просто нет, это не белые списки.
                else -> Status.UNKNOWN
            }
        }
    }

    /** Любой HTTP-ответ — сайт доступен; таймаут или сброс — нет. */
    private fun reachable(network: android.net.Network, url: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (network.openConnection(URL(url)) as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = "GET"
            }
            conn.responseCode > 0
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun isScreenOn(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
}
