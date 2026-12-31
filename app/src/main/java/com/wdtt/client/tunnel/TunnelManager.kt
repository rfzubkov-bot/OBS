package com.wdtt.client

import com.wdtt.client.tunnel.StepTimeoutAction
import com.wdtt.client.tunnel.stepTimeoutAction
import android.annotation.SuppressLint
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow

import androidx.compose.runtime.Stable

@Stable
data class LogEntry(
    val key: String,
    val message: String,
    val count: Int = 1,
    val priority: Int = 99, // 0 - Creds, 1 - DTLS, 2 - Ready, 3 - Stats, 99 - Errors/Other
    val isError: Boolean = false
)

object TunnelManager {
    // 100% защита от утечек: единый управляемый глобальный Scope
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var process: Process? = null
    private var readerJob: Job? = null
    private var watchdogJob: Job? = null
    private var detailedLogsJob: Job? = null
    private var wgHelper: WireGuardHelper? = null
    
    @Volatile
    private var isDetailedLogsEnabled = false
    @Volatile
    private var isConnectionPipelineEnabled = true

    // Error counters for circuit breaker
    private var floodCount = 0
    private var mismatchCount = 0
    private var refusedCount = 0
    private var currentHashErrorCount = 0
    private var wrapAuthTimeoutCount = 0
    private var processStartedAtMs = 0L
    private var lastActiveAtMs = 0L
    // 2.2.38: в этой сессии туннель уже работал — значит, пароль верный.
    @Volatile private var sessionConnected = false
    private var lastStatsReceivedAtMs = 0L
    @Volatile private var lastUplinkMb = 0.0
    @Volatile private var lastDownlinkMb = 0.0
    @Volatile private var lastUplinkChangedAtMs = 0L
    @Volatile private var lastDownlinkChangedAtMs = 0L
    private var lastReconnectAtMs = 0L
    private val reconnectMutex = Mutex()
    @Volatile private var keepWireGuardOnNextConfig = false
    @Volatile private var preservedWireGuardConfig: String? = null
    @Volatile
    private var preserveVpnDuringReconnect = false

    private const val STALE_STATS_MS = 90_000L
    private const val HEALTH_CHECK_GRACE_MS = 120_000L
    private const val MIN_RECONNECT_INTERVAL_MS = 10_000L
    private var activeHashIndex = 0 // 0: primary, 1: secondary
    private var currentParams: TunnelParams? = null
    // Имя unix-сокета (без "@") для передачи TUN fd в go_client в режиме rawtun.
    // Генерируется заново на каждый запуск в start(), читается в startLogReader().
    @Volatile
    private var rawTunSockName: String = ""
    private var lastContext: java.lang.ref.WeakReference<Context>? = null
    private var forceRegenerateUA = false // принудительная перегенерация UA при ошибках
    private var currentCaptchaMode = "wv" // режим обхода капчи: "wv" или "rjs"
    private var currentCaptchaSolveMethod = "auto" // "manual" или "auto"
    private var restartAttempts = 0
    private val maxRestartBackoffSec = 30

    private var activeProfileId = ""
    /** Имя профиля текущего подключения — для заголовка уведомления. */
    @Volatile var activeProfileName = ""
    /** Сколько профилей: кнопка «Сменить профиль» в уведомлении — от двух. */
    @Volatile var profileCount = 0
        private set
    /** 2.2.14: чем идёт туннель — «VK Teams», «VK» или «MAX» (для заголовка уведомления). */
    @Volatile var routeVia = "VK Teams"
        private set(v) { field = v; publishRoute() }
    /** 2.2.14: Go-клиент сейчас ходит до сервера напрямую ([МАРШРУТ] Напрямую до сервера). */
    @Volatile var routeDirect = false
        private set(v) { field = v; publishRoute() }
    /** 2.2.70: путь трафика для строки статуса на главном экране («через VK Teams», «WARP напрямую к Cloudflare»). */
    val route = MutableStateFlow("")
    private fun publishRoute() {
        route.value = NotificationFace.route(null, routeDirect, routeVia)
    }
    private var lastSavedTrafficMb = 0.0
    private var lastSessionTrafficMb = 0.0

    val running = MutableStateFlow(false)
    /** true с момента нажатия «Подключить» до запуска Go-процесса или ошибки/отмены. */
    val isConnecting = MutableStateFlow(false)

    /**
     * Имя доверенной сети Wi‑Fi, на которой подключение на паузе (туннель и VPN опущены,
     * служба ждёт выхода из сети); null — паузы нет.
     */
    val trustedPause = MutableStateFlow<String?>(null)

    /** Подключён, подключается или на паузе в доверенной сети: нажатие на переключатель — стоп. */
    fun sessionActive(): Boolean = running.value || isConnecting.value || trustedPause.value != null
    /** Epoch ms когда текущий Go-процесс стал running; 0 если не подключён. */
    val connectedSinceMs = MutableStateFlow(0L)
    val logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val unreadErrorCount = MutableStateFlow(0)
    /**
     * Последняя фатальная ошибка запуска, переживающая clearLogs(). Без этого
     * пользователь не успевал прочитать/скопировать текст ошибки вроде
     * "Ошибка запуска VPN: ..." — при повторном нажатии "Подключить" start()
     * вызывает clearLogs() и сообщение исчезает мгновенно вместе со всем логом.
     */
    val lastFatalError = MutableStateFlow<String?>(null)
    /** Причина последнего несостоявшегося подъёма VPN — для строки «Перезапуск не удался». */
    @Volatile private var lastVpnStartError: String? = null
    val config = MutableStateFlow<String?>(null)
    val stats = MutableStateFlow("Ожидание данных...")
    val activeWorkers = MutableStateFlow(0)
    /** 2.2.71: потоки по транспорту и потери к серверу из строки [СТАТИСТИКА] (клиент 2.2.71+). */
    val streamInfo = MutableStateFlow(StreamInfo())
    /** Server round trip from tunnel keepalives, ms; 0 — no data yet. */
    val pingMs = MutableStateFlow(0L)
    /** Session traffic in MB, down and up; null — no stats yet. */
    val trafficDownMb = MutableStateFlow<Double?>(null)
    val trafficUpMb = MutableStateFlow<Double?>(null)
    /** Data moved in that direction during the last stats window (beyond keepalives). */
    val downActive = MutableStateFlow(false)
    val upActive = MutableStateFlow(false)

    /** Clears live numbers when the tunnel goes down. */
    fun resetLiveStats() {
        pingMs.value = 0L
        trafficDownMb.value = null
        trafficUpMb.value = null
        downActive.value = false
        upActive.value = false
    }
    /** Traffic per stats window (3 s) that counts as activity: more than keepalives make. */
    private const val ACTIVITY_MB = 0.01
    /** No stats from the client this long: the ring stops saying «Подключено». */
    private const val LINK_SILENT_MS = 20_000L
    private const val LINK_SILENT_SLEEP_MS = 75_000L
    val isReconnecting = MutableStateFlow(false)
    /**
     * The tunnel is on but carries nothing right now (no network, all streams lost,
     * stats stopped): the ring shows it is reconnecting with this text instead of
     * «Подключено». Null while the connection works.
     */
    val linkProblem = MutableStateFlow<String?>(null)

    /** VPN на паузе (нет сети или слабая сеть): клиент остановлен, ждём сеть. Профиль тут ни при чём. */
    val pausedForNetwork: Boolean
        get() = running.value && process == null && linkProblem.value != null
    val connectionPipeline = MutableStateFlow(ConnectionPipelineState())
    /** Проверка соединения через VK (см. ConnectionDiagnostics, go_client/netdiag.go). */
    val diagnostics = MutableStateFlow(DiagnosticsState())
    @Volatile private var diagTriggerFile: java.io.File? = null
    /** Проверку попросили до запуска процесса — триггер создаётся вместе с ним. */
    @Volatile private var pendingManualDiag = false
    /** Экран включён — Go реже шлёт keepalive, пока он выключен (go_client/liveness.go). */
    @Volatile private var screenOn = true

    /**
     * 2.2.22: экран выключен и клиенту отправлен SCREEN_OFF — статистика от клиента
     * приходит раз в 30 с, а не 3 с; проверки по её свежести ждут дольше.
     */
    val statsSlow: Boolean get() = !screenOn && com.wdtt.client.lite.SleepMode.lowPowerKeepalive(sleepMode)
    /** Строки в stdin Go-процесса пишутся из разных потоков — не даём им перемешаться. */
    private val goStdinLock = Any()
    /** Плановый рестарт транспорта (смена сети): log reader не должен сбрасывать running. */
    @Volatile
    var transportRestartInProgress: Boolean = false
        private set

    fun formatUptime(elapsedMs: Long): String {
        val totalSec = (elapsedMs.coerceAtLeast(0L)) / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /**
     * Почему туннель сейчас опускается внутри сеанса — для перерыва в карточке «Время»
     * (2.2.21). Ставится перед markRunning(false), сбрасывается им же.
     */
    @Volatile private var downReason: String? = null

    /** Причина ближайшей остановки туннеля (кто остановил) — для перерыва в сеансе. */
    fun noteDownReason(reason: String) { downReason = reason }

    /**
     * 2.2.21: перезапусков подряд без единого готового потока. На 10-м подключение
     * останавливается с понятной причиной вместо бесконечных попыток.
     */
    @Volatile private var recoveryFailStreak = 0
    const val MAX_FAILED_RECOVERIES = 10

    private fun markRunning(value: Boolean) {
        val now = System.currentTimeMillis()
        if (!value && running.value) {
            com.wdtt.client.lite.SessionTracker.onDown(now, downReason ?: "связь прервалась")
        }
        downReason = null
        running.value = value
        // Время сеанса, а не текущего запуска клиента: перезапуски его не обнуляют.
        connectedSinceMs.value = if (value) com.wdtt.client.lite.SessionTracker.onRunning(now) else 0L
        if (!value) linkProblem.value = null
        if (!value) sessionConnected = false
        if (!value) {
            resetLiveStats()
            com.wdtt.client.lite.ProfileStatusClient.tunnelReady = false
            com.wdtt.client.lite.AppUpdate.tunnelReady = false
        }
    }
    
    val cooldownSeconds = MutableStateFlow(0)
    private var cooldownJob: Job? = null
    private var startJob: Job? = null
    private var stopJob: Job? = null
    private var pipelineHideJob: Job? = null
    private var pipelineStepTimeoutJob: Job? = null
    @Volatile
    private var connectingStartedAtMs = 0L
    private val startGate = Any()
    private const val CONNECT_STOP_GRACE_MS = 2_500L
    /** После успешного подключения схема скрывается, чтобы не занимать логи. */
    private const val PIPELINE_HIDE_AFTER_SUCCESS_MS = 4_000L
    /** Лимит на один шаг схемы (кроме Потоков и Капчи). */
    private const val PIPELINE_STEP_TIMEOUT_MS = 10_000L
    private const val PIPELINE_RAW_STEP_TIMEOUT_MS = 25_000L
    /** 2.2.40: одна попытка рукопожатия — 8 с, нужно несколько (журнал 24.12, 19:53, белые списки). */
    private const val PIPELINE_DTLS_STEP_TIMEOUT_MS = 40_000L
    /** Вход в несколько звонков через аккаунт VK может занять дольше. */
    private const val PIPELINE_VK_STEP_TIMEOUT_MS = 30_000L
    private const val SLOW_RECOVERY_MS = 5 * 60_000L
    /** Инкремент → MainActivity / SettingsTab открывают диалог ⚙️ настроек. */
    val openAppSettingsRequest = MutableStateFlow(0L)

    fun requestOpenAppSettings() {
        openAppSettingsRequest.value = System.currentTimeMillis()
    }

    /** Сразу показывает статус на вкладке «Логи», ещё до старта сервиса / VK auth. */
    fun beginConnecting(hint: String = "Подключение…") {
        if (running.value) return
        connectingStartedAtMs = System.currentTimeMillis()
        isConnecting.value = true
        stats.value = hint
        val ctx = lastContext?.get()
        if (ctx != null) {
            scope.launch {
                isConnectionPipelineEnabled = SettingsStore(ctx).connectionPipelineEnabled.first()
                if (!isConnectionPipelineEnabled) {
                    hideConnectionPipeline()
                } else if (isConnecting.value && !running.value) {
                    resetConnectionPipeline()
                }
            }
        }
        resetConnectionPipeline()
    }

    /** Вызывается из настроек при выключении схемы. */
    fun hideConnectionPipelineForSettings() {
        isConnectionPipelineEnabled = false
        hideConnectionPipeline()
    }

    fun cancelConnectingIfNeeded() {
        if (!isConnecting.value || running.value) return
        stop(force = true)
    }

    fun clearUnreadErrors() {
        unreadErrorCount.value = 0
    }

    // Добавляем лог с Деплоя
    fun addDeployErrorLog(message: String) {
        val hash = message.hashCode().toString()
        updateLog("deploy_err_$hash", "[ДЕПЛОЙ] $message", 99, true)
    }

    fun addDeploySuccessLog(message: String) {
        val hash = message.hashCode().toString() + System.currentTimeMillis()
        updateLog("deploy_ok_$hash", "[ДЕПЛОЙ] $message", 2, false)
    }

    fun addDeployLog(message: String) {
        val key = "deploy_info_${message.take(48).hashCode()}"
        updateLog(key, "[ДЕПЛОЙ] $message", 50, false)
    }

    fun addVkAuthLog(message: String, isError: Boolean = false, verbose: Boolean = false) {
        if (verbose && !isDetailedLogsEnabled && !isError) return
        val key = "vk_auth_dbg_${message.hashCode()}_${System.nanoTime()}"
        updateLog(key, "[VK Auth] $message", 5, isError)
    }

    fun addNetworkLog(message: String) {
        updateLog("network_event", message, 2, false)
        // Сеть, сон, пауза и «Авто» — в журнал подключения: без них не понять, почему туннель стоял.
        com.wdtt.client.lite.RawLog.add(message)
    }

    /**
     * Подробная диагностика подъёма Raw TUN (см. RawTunVpnService/RawTunEngine).
     * В отличие от addNetworkLog — каждый вызов отдельная строка, не схлопывается
     * с предыдущей: нужна полная последовательность шагов для разбора отказов
     * на конкретных устройствах/версиях Android, а не только последний шаг.
     *
     * В обычном (не подробном) режиме в UI-лог НЕ идёт вообще — иначе экран
     * логов забивается десятками уникальных строк на каждое подключение
     * (ключ включает System.nanoTime(), так что дедупликация updateLog их
     * никогда не схлопывает). Каждый вызывающий (RawTunEngine/RawTunVpnService/
     * TunFdBridge) уже пишет то же сообщение напрямую в android.util.Log
     * отдельно от этого метода — так что для logcat/кнопки "Поделиться" эти
     * строки всё равно доступны независимо от режима. isError всегда
     * показываем — реальная ошибка должна быть видна сразу, не только при
     * включённом подробном режиме.
     */
    fun addRawDiagLog(message: String, isError: Boolean = false) {
        if (!isDetailedLogsEnabled && !isError) return
        val key = "raw_diag_${message.hashCode()}_${System.nanoTime()}"
        updateLog(key, "[RAW-DIAG ${formatRawDiagTime()}] $message", 3, isError)
    }

    // HH:mm:ss.SSS — нужна именно миллисекундная точность, чтобы сопоставлять
    // моменты Android-стороны (TunFdBridge.sendOnce) с моментами go_client
    // (recvTunFD, свои [RAW-DIAG]-строки в stdout) при разборе таймлайна
    // подъёма Raw TUN на устройствах, где он подвисает. Новый Calendar на
    // каждый вызов — SimpleDateFormat не потокобезопасен, а этот лог зовут
    // и из RawTunEngine (Dispatchers.IO), и из RawTunVpnService.
    private fun formatRawDiagTime(): String {
        val c = java.util.Calendar.getInstance()
        return String.format(
            java.util.Locale.US, "%02d:%02d:%02d.%03d",
            c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE),
            c.get(java.util.Calendar.SECOND),
            c.get(java.util.Calendar.MILLISECOND)
        )
    }

    /** Последний текст каждой ошибки, ушедшей в журнал: не повторять одно и то же. */
    private val persistedErrors = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** true на потоке, который сейчас разбирает вывод Go-клиента. */
    private val parsingGoLine = ThreadLocal.withInitial { false }

    private fun updateLog(key: String, message: String, priority: Int, isError: Boolean = false) {
        // Ошибки — и в журнал за день: раньше «DNS недоступен» и «Переподключение
        // не удалось» были видны только на экране, и в журнале 09.12 VPN
        // пропадал на 4–8 минут без единой строки о причине.
        // Ошибки, разобранные из строк Go-клиента, в журнал уже попали самой
        // строкой клиента — второй раз с «[КЛИЕНТ]» их не пишем (журнал 11.12:
        // каждая ошибка потока шла дважды).
        if (isError && !parsingGoLine.get()!! && persistedErrors.put(key, message) != message) {
            com.wdtt.client.lite.RawLog.add("[КЛИЕНТ] $message")
        }
        if (isError) {
            val list = logs.value
            if (list.none { it.key == key }) {
                unreadErrorCount.value++
            }
        }
        logs.update { currentList ->
            val current = currentList.toMutableList()
            val index = current.indexOfFirst { it.key == key }

            if (index != -1) {
                // Обновляем текст и счётчик НА МЕСТЕ
                val entry = current[index]
                current[index] = entry.copy(count = entry.count + 1, message = message, priority = priority, isError = isError)
            } else {
                // Новая запись
                current.add(LogEntry(key, message, 1, priority, isError))
            }

            // Сортировка: по приоритету (наименьший сверху), затем ошибки
            // Приоритеты: Основной=1, Капча=5, Готов=10, Статы=100, Ошибки=200
            val sorted = current.sortedWith(compareBy({ it.priority }, { if (it.isError) 1 else 0 }, { it.key }))

            // Лимит 100 записей
            if (sorted.size > 100) sorted.take(100) else sorted
        }
    }

    fun start(context: Context, params: TunnelParams, isSwitching: Boolean = false, forceStart: Boolean = false) {
        android.util.Log.d("WDTT", "TunnelManager.start() called. isSwitching=$isSwitching, forceStart=$forceStart, running=${running.value}, connecting=${isConnecting.value}")
        synchronized(startGate) {
            if (running.value && !isSwitching) return
            if (!isSwitching) recoveryFailStreak = 0
            // Повторный START (сервис/UI) не должен убивать текущий вход в звонок.
            if (!isSwitching && startJob?.isActive == true) {
                android.util.Log.d("WDTT", "start() ignored: connect already in progress")
                return
            }
        }
        
        val appContext = context.applicationContext // Защита от Memory Leak
        
        // 2.2.57: перезапуск работавшего VPN без сети не выключает его, а повторяется.
        val keepTrying = isSwitching || restarting
        restarting = false
        if (!isSwitching) {
            com.wdtt.client.lite.SessionSummary.begin()
            lastStopReason = null
            clearLogs()
            resetTransportFallback()
            anonDisabledHandled = false
            teamsUnavailableHandled = false
            lastFatalError.value = null
            lastVpnStartError = null
            diagnostics.value = DiagnosticsState(requested = pendingManualDiag)
            // Флаг обновится в startJob через first()/collect; пока — кэш.
            currentParams = params
            resetConnectionPipeline()
            config.value = null
            connectingStartedAtMs = System.currentTimeMillis()
            isConnecting.value = true
            stats.value = "Подключение…"
            
            detailedLogsJob?.cancel()
            detailedLogsJob = scope.launch {
                launch {
                    SettingsStore(appContext).detailedLogs.collect {
                        isDetailedLogsEnabled = it
                    }
                }
                launch {
                    SettingsStore(appContext).connectionPipelineEnabled.collect { enabled ->
                        isConnectionPipelineEnabled = enabled
                        if (!enabled) hideConnectionPipeline()
                    }
                }
            }
            floodCount = 0
            mismatchCount = 0
            refusedCount = 0
            currentHashErrorCount = 0
            wrapAuthTimeoutCount = 0
            processStartedAtMs = 0L
            lastActiveAtMs = 0L
            lastStatsReceivedAtMs = 0L
            resetTransportTrafficHealth()
            keepWireGuardOnNextConfig = false
            preservedWireGuardConfig = null
            activeHashIndex = 0
            lastContext = java.lang.ref.WeakReference(appContext)
            forceRegenerateUA = false
            currentCaptchaMode = params.captchaMode
            currentCaptchaSolveMethod = params.captchaSolveMethod
            activeProfileId = ""
            lastSavedTrafficMb = 0.0
            lastSessionTrafficMb = 0.0
        }
        
        wgHelper = WireGuardHelper(appContext)

        synchronized(startGate) {
            if (!isSwitching && startJob?.isActive == true) {
                android.util.Log.d("WDTT", "start() ignored after prepare: already in progress")
                return
            }
            startJob = scope.launch {
            try {
                // Дожидаемся завершения фонового teardown от предыдущего stop()
                // (см. stop(): он больше не блокирует вызывающий поток через
                // runBlocking, а запускает teardown в stopJob асинхронно) —
                // иначе новый старт может поднять WireGuard/Raw поверх ещё не
                // до конца погашенного предыдущего интерфейса.
                stopJob?.join()
                isDetailedLogsEnabled = runCatching {
                    SettingsStore(appContext).detailedLogs.first()
                }.getOrDefault(false)
                if (!isSwitching) {
                    isConnectionPipelineEnabled = runCatching {
                        SettingsStore(appContext).connectionPipelineEnabled.first()
                    }.getOrDefault(true)
                    if (!isConnectionPipelineEnabled) {
                        hideConnectionPipeline()
                    } else if (!connectionPipeline.value.visible) {
                        resetConnectionPipeline()
                    }
                }

                if (!isSwitching) {
                    try {
                        activeProfileId = SettingsStore(appContext).currentProfileId.first()
                    } catch (_: Exception) {
                        activeProfileId = ""
                    }
                    val allProfiles = runCatching { com.wdtt.client.ProfilesStore(appContext).profiles.first() }.getOrDefault(emptyList())
                    profileCount = allProfiles.size
                    activeProfileName = allProfiles.firstOrNull { it.id == activeProfileId }?.name.orEmpty()
                }
                // vless:// vmess:// trojan:// ss:// key: Xray in the Go client, no VK call.
                // Bridge VLESS↔WDTT: the key goes through the WDTT profile prepared as usual.
                val bridgeLink = runCatching { SettingsStore(appContext).proxyBridgeLink.first() }.getOrDefault("").trim()
                    .takeIf { com.wdtt.client.lite.ProxyLinks.isProxyLink(it) }
                bridgeActive = bridgeLink != null
                val proxyLink = bridgeLink ?: params.connectionPassword.trim().takeIf { com.wdtt.client.lite.ProxyLinks.isProxyLink(it) }
                // 2.2.70: WARP и ключи VLESS/Trojan/SS идут напрямую к своему серверу — канал входа
                // (VK Teams, аккаунт VK, MAX) им не нужен. Раньше OBS всё равно входил в звонок VK
                // или MAX и переключал каналы, а клиент эти креды не использовал (журнал 29.12).
                val directLink = proxyLink != null && bridgeLink == null
                val targetHash = if (directLink) "proxy" else if (activeHashIndex == 0) params.vkHashes else params.secondaryVkHash
                
                // Robust hash parsing: split by comma, newline, or whitespace
                val teamsMode = params.vkAuthMode.equals(SettingsStore.VK_AUTH_TEAMS, ignoreCase = true) ||
                    params.vkAuthMode.equals(SettingsStore.VK_AUTH_DIRECT, ignoreCase = true)
                val parsedHashes = targetHash
                    .split(Regex("[,\\s\\n]+"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .take(SettingsStore.MAX_VK_HASHES)

                // В режиме VK Teams звонок не нужен: без хеша подставляем плейсхолдер
                // (движок создаёт свой звонок, хеш лишь различает группы потоков).
                val maxMode = params.vkAuthMode.equals(SettingsStore.VK_AUTH_MAX, ignoreCase = true)
                val hashList = when {
                    // MAX: звонок создаётся в группе MAX, хеши VK не нужны (2.2.13).
                    maxMode -> listOf(com.wdtt.client.max.PersonalMax.TURN_KEY)
                    parsedHashes.isEmpty() && teamsMode -> listOf("vkteams")
                    else -> parsedHashes
                }

                if (hashList.isEmpty()) {
                    updateLog("hash_error", "Ошибка: Хеш не указан", 99, true)
                    abortStart(isSwitching, "Хеш не указан")
                    return@launch
                }
                if (params.connectionPassword.isBlank()) {
                    updateLog("password_error", "Ошибка: пароль подключения не указан", 99, true)
                    abortStart(isSwitching, "Пароль не указан")
                    return@launch
                }
                if (
                    SettingsStore.normalizeConnectionMode(params.connectionMode) == SettingsStore.CONNECTION_MODE_SOCKS &&
                    params.socksAuthEnabled &&
                    (params.socksUsername.isBlank() || params.socksPassword.isBlank() ||
                        params.socksUsername.toByteArray().size > 255 || params.socksPassword.toByteArray().size > 255)
                ) {
                    updateLog("socks_auth_error", "Ошибка: заполните корректные логин и пароль SOCKS5", 99, true)
                    abortStart(isSwitching, "Не заполнены данные авторизации SOCKS5")
                    return@launch
                }

                val hashCount = hashList.size.coerceIn(1, SettingsStore.MAX_VK_HASHES)
                // Только вход через аккаунт VK ограничен TURN-квотой звонка (4 relay) и
                // требует входа в аккаунт. VK Teams, как и анонимный режим, создаёт свой
                // звонок на группу потоков — потоки считаются группами.
                val accountMode = params.vkAuthMode.equals(SettingsStore.VK_AUTH_ACCOUNT, ignoreCase = true) || maxMode
                val maxWorkers = when {
                    // 2.2.16: MAX — группа из 9 потоков (в 2.2.15 было 4, как у аккаунта VK).
                    maxMode -> SettingsStore.WORKERS_PER_VK_GROUP
                    accountMode -> SettingsStore.VK_ACCOUNT_MAX_WORKERS
                    // VK Teams создаёт свой звонок на каждые 2 группы потоков
                    // (go_client/creds_teams.go, teamsCallKey) и от числа хешей не зависит.
                    teamsMode -> SettingsStore.MAX_TOTAL_WORKERS
                    else -> SettingsStore.maxAnonymousWorkers(hashCount)
                }
                val totalWorkers = params.workersPerHash.coerceIn(1, maxWorkers)
                
                val hashMode = if (activeHashIndex == 0) "Основной" else "Запасной"
                updateLog("config_info", "[$hashMode] Хешей=$hashCount, Потоков=$totalWorkers", 1)


                // CRITICAL FIX: Use nativeLibraryDir with extractNativeLibs="true"
                val binaryPath = context.applicationInfo.nativeLibraryDir + "/libclient.so"
                val binaryFile = File(binaryPath)
                
                if (!binaryFile.exists()) {
                    updateLog("binary_error", "Ошибка: Бинарный файл не найден", 99, true)
                    abortStart(isSwitching, "Бинарный файл не найден")
                    return@launch
                }

                withContext(Dispatchers.IO) {
                    ensureTransportStopped(params.port, "новый запуск")
                    VkCaptchaProfile.writeForGo(appContext)
                }

                val cmd = mutableListOf(
                    binaryPath,
                    "-peer", params.peer,
                    "-vk", hashList.joinToString(","),
                    "-n", totalWorkers.toString(),
                    "-listen", "127.0.0.1:${params.port}"
                )

                val androidId = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "unknown"
                cmd.add("-device-id")
                cmd.add(androidId)
                // The server owner sees the phone model in the key's device list.
                cmd.add("-device-name")
                cmd.add(com.wdtt.client.lite.ProfileStatusClient.deviceName())

                cmd.add("-password")
                cmd.add(params.connectionPassword)

                // Captcha mode: wv или rjs
                cmd.add("-captcha-mode")
                cmd.add(params.captchaMode)

                val authModeArg = SettingsStore.goVkAuthArg(params.vkAuthMode)
                cmd.add("-vk-auth")
                cmd.add(authModeArg)

                if (authModeArg == SettingsStore.VK_AUTH_ANONYMOUS) {
                    cmd.add("-vk-anon-path")
                    cmd.add(params.vkAnonPath)
                    updateLog("vk_anon_path", "[КЛИЕНТ] Режим VK: ${params.vkAnonPath}", 1, false)
                } else if (authModeArg == SettingsStore.VK_AUTH_TEAMS) {
                    updateLog("vk_teams_mode", "[КЛИЕНТ] Режим VK: VK Teams (без аккаунта и ссылок)", 1, false)
                }

                cmd.add("-go-dns")
                cmd.add(params.goDnsArg)
                // DNS текущей сети (оператор или роутер Wi-Fi): запасной, если
                // выбранный DNS не отвечает, и основной для «Операторского».
                // На мобильной сети за DNS сети идут известные DNS оператора SIM (2.1.9):
                // они отвечают и при белых списках. На Wi‑Fi — как раньше.
                val simOperator = if (com.wdtt.client.lite.SimOperator.onCellular(appContext)) com.wdtt.client.lite.SimOperator.detect(appContext) else null
                val networkDns = com.wdtt.client.lite.SimOperator.withOperatorDns(NetworkDns.current(appContext), simOperator)
                if (simOperator != null) {
                    updateLog("sim_operator", "[СЕТЬ] Оператор SIM: ${simOperator.title} — его DNS в запасе", 1, false)
                }
                if (networkDns.isNotEmpty()) {
                    cmd.add("-dns-fallback")
                    cmd.add(networkDns.joinToString(","))
                }

                cmd.add("-obfs")
                cmd.add(SettingsStore.normalizeObfsMode(params.obfsMode))
                updateLog(
                    "obfs_mode",
                    "[СЕТЬ] Маскировка: ${SettingsStore.obfsModeDisplay(params.obfsMode)}",
                    1,
                    false
                )

                if (params.noDtls) {
                    cmd.add("-notls")
                    updateLog(
                        "no_dtls",
                        "[СЕТЬ] Транспорт: без DTLS (RTP-obfs напрямую, нужен сервер с -listen-direct)",
                        1,
                        false
                    )
                }

                val turnTransport = SettingsStore.normalizeTurnTransport(params.turnTransport)
                cmd.add("-turn-transport")
                cmd.add(turnTransport)
                if (turnTransport != SettingsStore.TURN_TRANSPORT_UDP &&
                    kotlinx.coroutines.runBlocking { com.wdtt.client.lite.LiteSettings(appContext).turnSplit.first() }
                ) {
                    cmd.add("-turn-split")
                    com.wdtt.client.lite.RawLog.add("[СЕТЬ] TURN по TCP: дробление первого запроса (эксперимент)")
                }
                val turnHosts = params.turnHosts.trim()
                if (turnHosts.isNotEmpty()) {
                    cmd.add("-turn")
                    cmd.add(turnHosts)
                }
                updateLog(
                    "turn_transport",
                    "[СЕТЬ] TURN: ${if (turnTransport == SettingsStore.TURN_TRANSPORT_MIXED) "TCP+UDP (смешанный)" else turnTransport.uppercase()}" +
                        if (turnHosts.isNotEmpty()) ", свои адреса: $turnHosts" else "",
                    1,
                    false
                )

                // Проверка соединения через VK: сама, если туннель не
                // поднимается, и по кнопке (файл-триггер, Go опрашивает его раз в секунду).
                val triggerFile = java.io.File(appContext.cacheDir, "diag.trigger")
                diagTriggerFile = triggerFile
                if (pendingManualDiag) {
                    pendingManualDiag = false
                    runCatching { triggerFile.writeText("1") }
                } else {
                    runCatching { triggerFile.delete() }
                }
                cmd.add("-diag-trigger")
                cmd.add(triggerFile.absolutePath)
                if (params.diagPorts.isNotBlank()) {
                    cmd.add("-diag-ports")
                    cmd.add(params.diagPorts)
                }
                if (params.diagKey.isNotBlank()) {
                    cmd.add("-diag-key")
                    cmd.add(params.diagKey)
                }

                val mode = SettingsStore.normalizeConnectionMode(params.connectionMode)
                cmd.add("-mode")
                when {
                    // rawtun: go_client понимает "-mode rawtun", TUN-fd прилетит позже через unix-сокет.
                    mode == SettingsStore.CONNECTION_MODE_RAWTUN -> {
                        cmd.add("rawtun")
                        rawTunSockName = TunFdBridge.newSocketName()
                        cmd.add("-tun-fd-sock")
                        cmd.add(TunFdBridge.goSockPath(rawTunSockName))
                        // Requests to the server API go through the tunnel (see go_client/api_tunnel.go).
                        val apiTarget = PeerAddress.host(params.peer) + ":" + com.wdtt.client.lite.ProfileStatusClient.apiPortFor(params.peer)
                        if (proxyLink != null) {
                            cmd += listOf("-proxy-link", proxyLink)
                            if (bridgeLink != null) {
                                cmd += "-proxy-bridge"
                                updateLog("proxy_bridge", "[СЕТЬ] Мост: ключ идёт через туннель WDTT (${params.peer})", 1, false)
                            }
                            val info = com.wdtt.client.lite.ProxyLinks.info(proxyLink)
                            updateLog("proxy_key", "[СЕТЬ] Ключ ${info?.title ?: "прокси"}: ${info?.host ?: ""}:${info?.port ?: ""} (Xray)", 1, false)
                        } else {
                            cmd += listOf("-api-proxy", com.wdtt.client.lite.ProfileStatusClient.TUNNEL_PROXY, "-api-target", apiTarget,
                                "-api-key", com.wdtt.client.lite.ProfileStatusClient.tunnelKey)
                            // 2.2.18: тип сети телефона для статистики мобильного трафика на сервере.
                            com.wdtt.client.NetTypeProbe.current(appContext).takeIf { it.isNotEmpty() }?.let { cmd += listOf("-net-type", it) }
                            // Проверка и загрузка обновлений тоже через туннель (go_client/release_proxy.go).
                            cmd += listOf("-release-proxy", com.wdtt.client.lite.AppUpdate.TUNNEL_PROXY)
                            com.wdtt.client.lite.AppUpdate.tunnelReady = false
                        }
                        // 2.2.63: Wi‑Fi без интернета — сокеты клиента идут через мобильную сеть.
                        com.wdtt.client.lite.CellFallback.handle.takeIf { it != 0L }?.let { cmd += listOf("-net-handle", it.toString()) }
                        com.wdtt.client.lite.ProfileStatusClient.tunnelHost = PeerAddress.host(params.peer)
                        com.wdtt.client.lite.ProfileStatusClient.tunnelReady = false
                        updateLog("conn_mode", "[СЕТЬ] Режим: VPN (raw-IP, без WireGuard)", 1, false)
                    }
                    mode == SettingsStore.CONNECTION_MODE_VPN -> {
                        cmd.add("vpn")
                        updateLog("conn_mode", "[СЕТЬ] Режим: VPN (WireGuard)", 1, false)
                    }
                    else -> {
                        cmd.add("socks")
                        val lan = params.socksAuthEnabled &&
                            kotlinx.coroutines.runBlocking { com.wdtt.client.lite.LiteSettings(appContext).lanProxy.first() }
                        // Для своей сети порт открыт наружу — только с логином и паролем.
                        val socks = if (lan) "0.0.0.0:${params.socksPort}" else params.socksListenAddress
                        cmd.add("-socks")
                        cmd.add(socks)
                        if (params.socksAuthEnabled) {
                            cmd.add("-socks-auth")
                            cmd.add("-socks-user")
                            cmd.add(params.socksUsername)
                            cmd.add("-socks-pass")
                            cmd.add(params.socksPassword)
                        }
                        val authLabel = if (params.socksAuthEnabled) ", с авторизацией" else ""
                        updateLog("conn_mode", "[СЕТЬ] Режим: SOCKS5 ($socks$authLabel), без VPN", 1, false)
                    }
                }

                setConnectionPipelineCurrent(ConnectionStep.DNS)
                var dnsProbe = GoDnsProbe.check(params.goDnsArg, networkDns = networkDns)
                if (isSwitching && !dnsProbe.reachable) {
                    for (attempt in 2..4) {
                        updateLog(
                            "go_dns_reconnect_wait",
                            "[СЕТЬ] DNS ещё не готов после смены сети. Повторяем проверку ($attempt/4)...",
                            50,
                            false,
                        )
                        delay(2_000)
                        dnsProbe = GoDnsProbe.check(params.goDnsArg, networkDns = networkDns)
                        if (dnsProbe.reachable) break
                    }
                }
                if (!dnsProbe.reachable) {
                    // Запасной вариант: для обычного выбора — DNS сети, для
                    // «Операторского» — Яндекс. Go-клиент переключается так же.
                    val isOperator = params.goDnsArg.trim().equals("operator", ignoreCase = true)
                    val fallback = when {
                        isOperator -> GoDnsProbe.check("yandex")
                        networkDns.isNotEmpty() -> GoDnsProbe.checkServers("DNS сети", networkDns)
                        else -> null
                    }
                    if (fallback?.reachable == true) {
                        updateLog(
                            "go_dns_fallback",
                            "[СЕТЬ] ${dnsProbe.title} не отвечает — используем ${fallback.title} (${fallback.okHosts.joinToString(", ")})",
                            50,
                            false
                        )
                        dnsProbe = fallback
                    } else if (fallback != null) {
                        updateLog(
                            "go_dns_fallback_fail",
                            "[СЕТЬ] Запасной ${fallback.title} тоже недоступен: ${fallback.statusText}",
                            50,
                            true
                        )
                    }
                }
                // 2.2.37: проверка DNS не останавливает туннель, если интернет есть, — у клиента
                // свой запасной DNS (журнал 24.12, 19:52: VPN выключился совсем).
                if (!dnsProbe.reachable && !com.wdtt.client.lite.InternetCheck.direct()) {
                    updateLog(
                        "go_dns_precheck_fail",
                        "[СЕТЬ] DNS недоступен: ${dnsProbe.statusText}",
                        50,
                        true
                    )
                    failConnectionPipeline(ConnectionStep.DNS)
                    updateLog(
                        "go_dns_tip",
                        "[СЕТЬ] Смените DNS в ⚙️ → Сеть (Операторский / Яндекс / Cloudflare / Google / DoH / Свой)",
                        50,
                        true
                    )
                    abortStart(keepTrying, NO_NETWORK)
                    return@launch
                } else {
                    val dnsState = if (dnsProbe.reachable) "DNS доступен" else "DNS не ответил, интернет есть — продолжаю"
                    updateLog("go_dns_precheck_ok", "[СЕТЬ] $dnsState: ${dnsProbe.statusText}", 1, false)
                    advanceConnectionPipeline(ConnectionStep.DNS, ConnectionStep.VK)
                }

                // Только вход через аккаунт VK добывает TURN-креды через WebView заранее.
                // VK Teams получает креды внутри движка (гость Teams создаёт звонок сам),
                // поэтому вход в аккаунт и -vk-creds-file ему не нужны.
                if (directLink) {
                    updateLog("direct_link", "[КАНАЛ] Профиль идёт напрямую к своему серверу — канал входа не нужен", 1, false)
                    advanceConnectionPipeline(ConnectionStep.VK, ConnectionStep.WRAP)
                } else if (maxMode && com.wdtt.client.max.PersonalMax(appContext).needsLogin()) {
                    // 2.2.65: вход в MAX истёк — не пробуем, сразу следующий канал.
                    val msg = "нужен новый вход в MAX"
                    if (fallBackChannel(appContext, SettingsStore.VK_AUTH_MAX, keepTrying, msg)) return@launch
                    updateLog("max_auth_fail", "[MAX] Войдите в MAX заново или выберите другой канал", 99, true)
                    abortStart(isSwitching, "MAX: $msg")
                    return@launch
                }
                if (maxMode && !directLink) {
                    try {
                        stats.value = "MAX: вход в звонок…"
                        updateLog("max_auth_start", "[MAX] Получаю TURN звонков MAX…", 5, false)
                        setConnectionPipelineCurrent(ConnectionStep.VK)
                        val creds = com.wdtt.client.max.PersonalMax(appContext).credentials()
                        val credsFile = VkAuthWebViewManager.writeCredsFile(appContext, mapOf(com.wdtt.client.max.PersonalMax.TURN_KEY to creds))
                        cmd.add("-vk-creds-file")
                        cmd.add(credsFile.absolutePath)
                        stats.value = "Запуск туннеля…"
                        updateLog("max_auth_ok", "[MAX] TURN MAX получен", 5, false)
                        advanceConnectionPipeline(ConnectionStep.VK, ConnectionStep.WRAP)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val msg = e.message ?: e::class.java.simpleName
                        if (com.wdtt.client.lite.ChannelFallback.maxLoginExpired(msg)) {
                            com.wdtt.client.max.PersonalMax(appContext).markNeedsLogin()
                            updateLog("max_login_expired", "[MAX] Вход в MAX истёк — MAX не пробую, пока не войдёте заново (Настройки → «Вход в звонок»)", 1, false)
                        }
                        if (fallBackChannel(appContext, SettingsStore.VK_AUTH_MAX, keepTrying, msg)) return@launch
                        updateLog("max_auth_fail", "[MAX] Не удалось получить TURN MAX: $msg", 99, true)
                        abortStart(isSwitching, "MAX: $msg")
                        return@launch
                    }
                } else if (!directLink && params.vkAuthMode.equals(SettingsStore.VK_AUTH_ACCOUNT, ignoreCase = true)) {
                    try {
                        stats.value = "VK: вход в звонок…"
                        updateLog("vk_auth_start", "[VK Auth] Вход в звонок…", 5, false)
                        setConnectionPipelineCurrent(ConnectionStep.VK)
                        val credsByHash = VkAuthWebViewManager.authenticateAll(appContext, hashList)
                        val credsFile = VkAuthWebViewManager.writeCredsFile(appContext, credsByHash)
                        cmd.add("-vk-creds-file")
                        cmd.add(credsFile.absolutePath)
                        stats.value = "Запуск туннеля…"
                        updateLog("vk_auth_ok", "[VK Auth] TURN OK (${credsByHash.size})", 5, false)
                        advanceConnectionPipeline(ConnectionStep.VK, ConnectionStep.WRAP)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: BackgroundJoinTimeout) {
                        // 2.2.3: OBS не на экране, войти в звонок некому — этот запуск идёт
                        // через VK Teams (без аккаунта), чтобы туннель не лежал минутами.
                        // Настройка не меняется: следующий запуск снова через аккаунт.
                        val i = cmd.indexOf("-vk-auth")
                        if (i >= 0 && i + 1 < cmd.size) cmd[i + 1] = SettingsStore.VK_AUTH_TEAMS
                        updateLog(
                            "vk_auth_bg_teams",
                            "[VK Auth] Вход в звонок не удался, пока ОБС не на экране — временно подключаюсь через VK Teams",
                            1,
                            false,
                        )
                        stats.value = "Запуск туннеля…"
                        advanceConnectionPipeline(ConnectionStep.VK, ConnectionStep.WRAP)
                    } catch (e: Exception) {
                        val msg = e.message ?: e::class.java.simpleName
                        if (switchToBackupVkAccount(appContext, msg)) return@launch
                        if (fallBackChannel(appContext, SettingsStore.VK_AUTH_ACCOUNT, keepTrying, msg)) return@launch
                        updateLog("vk_auth_fail", "Ошибка авторизации VK: $msg", 99, true)
                        failConnectionPipeline(ConnectionStep.VK)
                        abortStart(isSwitching, msg)
                        return@launch
                    }
                }

                if (!isActive) {
                    abortStart(isSwitching, "Подключение прервано")
                    return@launch
                }

                routeDirect = false
                routeVia = when {
                    directLink && proxyLink.orEmpty().trim().lowercase().startsWith("warp://") -> NotificationFace.VIA_WARP
                    directLink -> NotificationFace.VIA_KEY
                    maxMode -> "MAX"
                    cmd.getOrNull(cmd.indexOf("-vk-auth") + 1) == SettingsStore.VK_AUTH_ACCOUNT -> "VK"
                    else -> "VK Teams"
                }
                val pb = ProcessBuilder(cmd)
                pb.directory(context.filesDir) // Устанавливаем рабочую директорию
                pb.redirectErrorStream(true)
                
                // Set LD_LIBRARY_PATH
                val env = pb.environment()
                env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
                // Время в журнале клиента — местное, как у строк приложения.
                env["OBS_TZ_OFFSET"] = (java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000).toString()
                // 2.2.7: «Ускорять видео» — QUIC переводится на TCP (go_client/quic_block.go, только rawtun).
                if (runCatching { SettingsStore(context).blockQuic.first() }.getOrDefault(true)) {
                    env["OBS_BLOCK_QUIC"] = "1"
                }
                // 2.2.9: прямой маршрут до сервера, VK в запасе (go_client/direct_route.go, только rawtun).
                // 2.2.15: только в канале «Прямой»; в остальных каналах — принудительно через выбранный.
                if (params.vkAuthMode.equals(SettingsStore.VK_AUTH_DIRECT, ignoreCase = true)) {
                    env["OBS_DIRECT_ROUTE"] = "1"
                }

                com.wdtt.client.lite.RawLog.marker("запуск клиента: режим ${params.connectionMode}, потоков ${params.workersPerHash}")
                idleParked = false // новый клиент стартует со всеми потоками
                process = pb.start()
                processStartedAtMs = System.currentTimeMillis()
                if (!screenOn && com.wdtt.client.lite.SleepMode.lowPowerKeepalive(sleepMode)) writeGoCommand("SCREEN_OFF")
                // Белые списки уже известны: прямой путь до сервера не пробовать (2.2.13).
                if (com.wdtt.client.WhitelistProbe.status.value == com.wdtt.client.WhitelistProbe.Status.WHITELIST) writeGoCommand("WHITELIST_ON")
                reportNetInfo(appContext)
                wrapAuthTimeoutCount = 0
                lastActiveAtMs = 0L
                lastStatsReceivedAtMs = System.currentTimeMillis()
                if (!isSwitching) {
                    transportRestartInProgress = false
                }
                isConnecting.value = false
                markRunning(true)
                stats.value = "Ожидание данных..."
                startLogReader()
                startWatchdog(appContext, params)

            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!isSwitching) {
                    updateLog("start_cancelled", "Подключение отменено", 50, false)
                    finishConnectingFailed()
                }
                throw e
            } catch (e: Exception) {
                if (isSwitching) {
                    handleSwitchingStartFailed("Критическая ошибка: ${e.message}")
                } else {
                    updateLog("critical_start_error", "Критическая ошибка запуска: ${e.message}", 99, true)
                    e.printStackTrace()
                    finishConnectingFailed()
                }
            }
        }
        }
    }

    private const val NO_NETWORK = "DNS недоступен"

    /** Следующий запуск — перезапуск работавшего VPN (TunnelControl.restart), а не включение. */
    @Volatile internal var restarting = false

    private fun abortStart(isSwitching: Boolean, message: String) {
        // 2.2.16: причина попадает в итог сессии («[ИТОГ] … · причина не указана» в журнале 14.12).
        if (lastStopReason.isNullOrBlank()) lastStopReason = message
        if (isSwitching) {
            handleSwitchingStartFailed(message)
        } else {
            finishConnectingFailed()
        }
    }

    private fun finishConnectingFailed() {
        transportRestartInProgress = false
        isConnecting.value = false
        markRunning(false)
        interruptDiagnostics()
        if (stats.value == "Подключение…" ||
            stats.value.startsWith("VK:") ||
            stats.value == "Запуск туннеля…"
        ) {
            stats.value = "Ожидание данных..."
        }
    }

    /**
     * Останавливает raw-VPN, если текущая (ещё не сброшенная) сессия была в
     * этом режиме — синхронно (blocking), чтобы к моменту возврата из stop()
     * TUN/VpnService уже были закрыты. Раньше это запускалось fire-and-forget
     * в отдельной корутине и не дожидалось завершения — при быстром
     * переключении режима (Raw -> VPN) новый go_client мог начать
     * подниматься раньше, чем предыдущая Raw-сессия успевала освободить
     * ресурсы, что иногда приводило к "WireGuard start failed" на новом
     * старте. stopLocked() внутри RawTunEngine.stop() лёгкая (closeTun +
     * stopService), так что runBlocking здесь не создаёт заметной задержки.
     */
    private fun stopRawTunIfNeeded() {
        if (currentParams?.isRawTunMode != true) return
        val ctx = lastContext?.get() ?: return
        runBlocking { runCatching { RawTunEngine.stop(ctx) } }
    }

    /** Вызывается из RawTunVpnService.onRevoke() — система сама отозвала VPN-разрешение. */
    fun onRawTunRevoked() {
        TunnelControl.logStop("система отозвала VPN (включён другой VPN или разрешение снято)")
        RawTunEngine.onVpnRevoked()
    }

    private fun handleReconnectFailed(reason: String) {
        transportRestartInProgress = false
        isReconnecting.value = false
        updateLog("reconnect_fail", "❌ Переподключение не удалось: $reason", 99, true)
        scope.launch(Dispatchers.Main) {
            wgHelper?.stopTunnel()
            stop(force = true)
        }
    }

    @Volatile private var reconnectRetryJob: Job? = null
    @Volatile private var reconnectRetryStreak = 0

    /**
     * Перезапуск транспорта не удался (чаще всего нет интернета: DNS не
     * отвечает). Раньше VPN тут выключался совсем (handleReconnectFailed →
     * stop) и поднимался только сторожем через 4–8 минут. Теперь VPN остаётся
     * включённым, а перезапуск повторяется: 15 с, 30 с, дальше раз в минуту.
     * Выключить совсем можно только кнопкой.
     */
    private fun handleSwitchingStartFailed(reason: String) {
        // Туннель уже выключают (кнопка, плитка, «Авто» меняет профиль): клиент
        // умер из-за этой остановки. Нельзя снова ставить running = true —
        // иначе новый запуск считает, что VPN ещё работает, и не стартует
        // (журнал 10.12, 00:12: VPN лежал 4 минуты).
        if (currentParams == null) {
            transportRestartInProgress = false
            isReconnecting.value = false
            com.wdtt.client.lite.RawLog.add("[КЛИЕНТ] Клиент остановлен вместе с туннелем ($reason) — повтор не нужен")
            return
        }
        transportRestartInProgress = false
        isReconnecting.value = false
        isConnecting.value = false
        markRunning(true)
        activeWorkers.value = 0
        reconnectRetryStreak++
        // 2.2.22: попытка без DNS — сети нет, к 10 неудачам подряд не считается; повтор раз в минуту.
        val noNetwork = reason == NO_NETWORK
        if (noNetwork && recoveryFailStreak > 0) recoveryFailStreak--
        val waitMs = if (noNetwork) 60_000L else when (reconnectRetryStreak) {
            1 -> 15_000L
            2 -> 30_000L
            else -> 60_000L
        }
        linkProblem.value = "Нет связи: $reason. Повтор через ${waitMs / 1000} с"
        updateLog("soft_reconnect_fail", "⚠ Перезапуск не удался: $reason", 99, true)
        com.wdtt.client.lite.RawLog.add(
            "[КЛИЕНТ] Перезапуск не удался ($reason) — VPN не выключаю, повтор через ${waitMs / 1000} с (попытка $reconnectRetryStreak)"
        )
        val keepVpn = preserveVpnDuringReconnect
        reconnectRetryJob?.cancel()
        reconnectRetryJob = scope.launch {
            if (noNetwork && reconnectRetryStreak <= 2) {
                // 2.2.57: сеть часто возвращается через секунды — минуту не выжидаем.
                // 2.2.61: проверка каждые 3 с вместо 10.
                delay(3_000)
                com.wdtt.client.lite.InternetCheck.waitFor(waitMs - 3_000)
            } else {
                delay(waitMs)
            }
            if (currentParams == null || process != null) return@launch
            reconnectAll("повтор после: $reason", force = true, preserveVpn = keepVpn)
        }
    }

    @SuppressLint("StaticFieldLeak")
    private fun startLogReader() {
        readerJob = scope.launch {
            val observedProcess = process ?: return@launch
            val reader = observedProcess.inputStream.bufferedReader()
            var collectingConfig = false
            val configBuilder = StringBuilder()
            var collectingRawConfig = false
            val rawConfigBuilder = StringBuilder()

            try {
                var lastResetTime = System.currentTimeMillis()
                val statsThinner = com.wdtt.client.lite.StatsThinner()

                // forEachLine блокирующий: весь разбор идёт на одном потоке, флаг
                // снимается в finally, когда поток вернётся в пул.
                parsingGoLine.set(true)
                try { reader.forEachLine { line ->
                    if (statsThinner.keep(line, System.currentTimeMillis())) com.wdtt.client.lite.RawLog.add(line)
                    if (line.contains("[API] Запросы к серверу через туннель")) {
                        com.wdtt.client.lite.ProfileStatusClient.tunnelReady = true
                    }
                    if (line.contains("[ТУННЕЛЬ]") &&
                        (line.contains("Стоит весь туннель") || line.contains("Нет ни одного рабочего потока"))
                    ) {
                        // Падения потоков от нашего же сброса — не «TCP рвётся».
                        ignoreTransportDropsUntilMs = System.currentTimeMillis() + 30_000L
                        val peer = currentParams?.peer.orEmpty()
                        lastContext?.get()?.let { com.wdtt.client.lite.AutoSwitch.onTunnelStalled(it, peer) }
                    }
                    if (line.contains("[TURN] Квота relay исчерпана") || line.contains("Allocation Quota")) {
                        lastQuotaErrorAtMs = System.currentTimeMillis()
                    }
                    // Прямой путь до сервера пропал — частый первый признак белых списков: проверить сразу (2.2.13).
                    if (line.contains("[МАРШРУТ] Напрямую до сервера")) routeDirect = true
                    if (line.contains("[МАРШРУТ] Через VK") || line.contains("[МАРШРУТ] Белые списки: прямой путь")) routeDirect = false
                    if (line.contains("[МАРШРУТ] Через VK") && line.contains("не отвечает")) {
                        com.wdtt.client.WhitelistProbe.suspect("прямой путь до сервера перестал отвечать")
                    }
                    if (line.contains("[UPDATE] Проверка обновлений через туннель")) {
                        com.wdtt.client.lite.AppUpdate.tunnelReady = true
                    }
                    // Периодический сброс счетчиков ошибок (раз в 60 сек)
                    val now = System.currentTimeMillis()
                    if (now - lastResetTime > 60000) {
                        refusedCount = 0
                        floodCount = 0
                        mismatchCount = 0
                        currentHashErrorCount = 0
                        lastResetTime = now
                    }

                    // Чистим лог от даты из Go (например, "2023/10/24 12:34:56.123456 [ВОРКЕР...")
                    val msgPrefixReplaced = line.replace(Regex("^\\d{4}/\\d{2}/\\d{2}\\s\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?\\s"), "")
                    val lineTrim = msgPrefixReplaced.trim()

                    // SOCKS IPv6: туннель только IPv4 — клиент сам уйдёт на A-запись.
                    if (isBenignSocksIpv6Noise(lineTrim)) {
                        return@forEachLine
                    }

                    // Проверка соединения: машинные события и её же строки лога
                    // разбираем здесь, до эвристик ниже (в тексте шагов бывают
                    // «timeout», «refused» и т.п., которые не должны их запускать).
                    if (lineTrim.startsWith(ConnectionDiagnostics.LINE_PREFIX)) {
                        onDiagnosticsEvent(lineTrim)
                        return@forEachLine
                    }
                    if (lineTrim.startsWith("[ДИАГ]")) {
                        logDiagnosticsLine(lineTrim)
                        return@forEachLine
                    }

                    val isError = lineTrim.contains("Ошибка", true) || lineTrim.contains("error", true) || lineTrim.contains("FAIL", true) || lineTrim.contains("timeout", true) || lineTrim.contains("refused", true) || lineTrim.contains("FATAL_AUTH", true)

                    // 0. FATAL AUTH — мгновенная остановка (пароль / срок / устройство)
                    if (lineTrim.contains("FATAL_AUTH")) {
                        val reason = when {
                            // The client appends a generic hint to every reason, so the
                            // specific reasons are checked before the generic one.
                            lineTrim.contains("другому устройству") -> "Пароль привязан к другому устройству"
                            lineTrim.contains("срок действия пароля истёк") -> "Срок действия пароля истёк"
                            lineTrim.contains("неверный пароль") -> "Неверный пароль подключения"
                            else -> "Ошибка авторизации"
                        }
                        handleCriticalError("\uD83D\uDD12 $reason. Воркеры остановлены.")
                        return@forEachLine
                    }

                    // 0a. WRAP auth timeout — не фатально для отдельного воркера.
                    // Критичным считаем только ситуацию, когда за стартовое окно не поднялся ни один поток.
                    if (lineTrim.contains("WRAP_AUTH_TIMEOUT", true)) {
                        if (activeWorkers.value > 0) {
                            wrapAuthTimeoutCount = 0
                            updateLog(
                                "wrap_timeout_recovered",
                                "[WRAP] Один поток не прошёл handshake, активных=${activeWorkers.value}; повторяем",
                                50,
                                true
                            )
                        } else {
                            wrapAuthTimeoutCount++
                            updateLog(
                                "wrap_timeout_wait",
                                wrapHandshakeWaitMessage(wrapAuthTimeoutCount),
                                50,
                                true
                            )
                            updateLog(
                                "wrap_timeout_hint",
                                "[ПОДСКАЗКА] Проверьте пароль профиля, IP/порт сервера и что wdtt-server запущен. " +
                                    "Если VK режет UDP — попробуйте другую сеть или меньше потоков.",
                                50,
                                true
                            )
                            if (activeWorkers.value <= 0) {
                                failConnectionPipeline(ConnectionStep.DTLS)
                            }
                        }
                        return@forEachLine
                    }

                    // 0b. CAPTCHA_SOLVE — запрос от Go для WBV-режима.
                    if (lineTrim.startsWith("CAPTCHA_SOLVE|")) {
                        val payload = lineTrim.substringAfter("CAPTCHA_SOLVE|")
                        val parts = payload.split("|", limit = 3)
                        when (parts.size) {
                            3 -> {
                                val requestMode = parts[0]
                                val redirectUri = parts[1]
                                val sessionToken = parts[2]
                                scope.launch {
                                    handleCaptchaSolve(requestMode, redirectUri, sessionToken)
                                }
                            }
                            2 -> {
                                val redirectUri = parts[0]
                                val sessionToken = parts[1]
                                scope.launch {
                                    handleCaptchaSolve("selected", redirectUri, sessionToken)
                                }
                            }
                            else -> {
                                writeCaptchaResult("error:invalid CAPTCHA_SOLVE format")
                            }
                        }
                        return@forEachLine
                    }

                    // 0c. VK_AUTH_REQUIRED — обновление TURN через аккаунт VK
                    if (lineTrim.startsWith("VK_AUTH_REQUIRED|")) {
                        val hash = lineTrim.substringAfter("VK_AUTH_REQUIRED|").trim()
                        if (hash.isNotEmpty()) {
                            scope.launch {
                                handleVkAuthRequired(hash)
                            }
                        }
                        return@forEachLine
                    }

                    // 1. ПРЕДОХРАНИТЕЛЬ (Circuit Breaker)
                    if (isError) {
                        when {
                            lineTrim.contains("Flood control", true) -> {
                                floodCount++
                                if (floodCount >= 5) {
                                    handleCriticalError("Flood Control (ВК ограничил ваш IP). Попробуйте позже.")
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("ip mismatch", true) -> {
                                mismatchCount++
                                if (mismatchCount >= 5) {
                                    handleCriticalError("IP Mismatch (IP утерян). Попробуйте переподключиться.")
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("connection refused", true) || lineTrim.contains("timeout", true) -> {
                                // Огромный лимит, потому что каждый воркер кидает эту ошибку при смене сети
                                refusedCount++
                                if (refusedCount >= 400) {
                                    handleCriticalError("Критическое отсутствие сети (400+ таймаутов). Отключение.")
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("9000") || lineTrim.contains("Call not found", true) -> {
                                currentHashErrorCount++
                                // Нужно больше попыток, так как 1 воркер может спамить
                                if (currentHashErrorCount >= 10) {
                                    handleHashError()
                                    return@forEachLine
                                }
                            }
                        }
                    }

                    // 1. Статистика (Обновляемая строка)
                    if (lineTrim.contains("[СТАТИСТИКА]")) {
                        val msg = lineTrim.substringAfter("[СТАТИСТИКА]").trim()
                        stats.value = msg
                        lastStatsReceivedAtMs = now

                        streamInfo.value = StreamInfo.parse(msg)
                        val match = Regex("Активных:\\s*(\\d+)").find(msg)
                        if (match != null) {
                            val active = match.groupValues[1].toIntOrNull() ?: 0
                            noteActiveForTransport(active)
                            activeWorkers.value = active
                            if (active == 0 && lastActiveAtMs > 0L && !transportRestartInProgress) {
                                linkProblem.value = "Связь потеряна, восстанавливаю…"
                            }
                            if (active > 0) {
                                linkProblem.value = null
                                lastActiveAtMs = now
                                wrapAuthTimeoutCount = 0
                                sessionConnected = true
                                if (connectionPipeline.value.failed == null) {
                                    finishConnectionPipeline()
                                }
                            }
                        }

                        // Парсинг и инкрементальное сохранение трафика для активного профиля
                        val matchTraffic = Regex("Трафик:\\s*([\\d.,]+)").find(msg)
                        val currentTraffic = matchTraffic?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        if (currentTraffic != null) {
                            lastSessionTrafficMb = currentTraffic
                            val profId = activeProfileId
                            if (profId.isNotEmpty()) {
                                val diff = currentTraffic - lastSavedTrafficMb
                                if (diff >= 1.0) { // Каждые 1 МБ трафика
                                    val toSave = diff
                                    scope.launch {
                                        try {
                                            val ctx = lastContext?.get() ?: return@launch
                                            ProfilesStore(ctx).incrementProfileTraffic(profId, toSave)
                                        } catch (_: Exception) {}
                                    }
                                    lastSavedTrafficMb = currentTraffic
                                }
                            }
                        }

                        val downlinkMb = Regex("↓\\s*([\\d.,]+)").find(msg)
                            ?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        pingMs.value = Regex("Пинг:\\s*(\\d+)").find(msg)
                            ?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                        PingHistory.add(pingMs.value)
                        val uplinkMb = Regex("↑\\s*([\\d.,]+)").find(msg)
                            ?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        if (downlinkMb != null) {
                            val prev = trafficDownMb.value
                            downActive.value = prev != null && downlinkMb - prev >= ACTIVITY_MB
                            trafficDownMb.value = downlinkMb
                        }
                        if (uplinkMb != null) {
                            val prev = trafficUpMb.value
                            upActive.value = prev != null && uplinkMb - prev >= ACTIVITY_MB
                            trafficUpMb.value = uplinkMb
                        }
                        com.wdtt.client.lite.SessionTracker.onStats(now, downlinkMb, uplinkMb, pingMs.value)
                        com.wdtt.client.lite.LinkHistory.onStats(now, downlinkMb, uplinkMb, pingMs.value) {
                            lastContext?.get()?.let(com.wdtt.client.lite.LinkHistory::readDbm)
                        }
                        if (downlinkMb != null && uplinkMb != null) {
                            if (downlinkMb > lastDownlinkMb) lastDownlinkChangedAtMs = now
                            if (uplinkMb > lastUplinkMb) lastUplinkChangedAtMs = now
                            lastDownlinkMb = downlinkMb
                            lastUplinkMb = uplinkMb
                        }

                        updateLog("stats", "[СТАТИСТИКА] $msg", 3, false)
                        return@forEachLine
                    }

                    // 2. Этапы подключения и Ошибки
                    when {

                        // ═══ Авто-оркестратор капчи ═══
                        lineTrim.contains("[КАПЧА] AUTO:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] AUTO:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()

                            val isErr = text.contains("ошибка", true) ||
                                text.contains("timeout", true) ||
                                text.contains("не решил", true)
                            val stableKey = when {
                                text.contains("старт") -> "captcha_auto_1"
                                text.contains("Go v2") && text.contains("2 попыт") -> "captcha_auto_2"
                                text.contains("WBV Auto попытка") -> "captcha_auto_3"
                                text.contains("финальная") -> "captcha_auto_4"
                                text.contains("ручной WebView") -> "captcha_auto_5"
                                text.contains("решил") || text.contains("решила") -> "captcha_auto_done"
                                else -> "captcha_auto_${text.take(18).hashCode()}"
                            }
                            updateLog(stableKey, "[КАПЧА AUTO] $text", 5, isErr)
                        }

                        // ═══ RJS капча логи: [КАПЧА RJS] со стабильными ключами-шагами ═══
                        lineTrim.contains("[КАПЧА] RJS:") -> {
                            // Удаляем тайминги и лишние скобки: (123мс), (diff=2), (общее время...)
                            var text = lineTrim.substringAfter("[КАПЧА] RJS:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()
                            
                            val stableKey = when {
                                text.contains("Загрузка") || text.contains("fetch") -> "captcha_rjs_1"
                                text.contains("PoW") -> "captcha_rjs_2"
                                text.contains("осматривает") || text.contains("человек") -> "captcha_rjs_3"
                                text.contains("captchaNotRobot") || text.contains("Отправка") -> "captcha_rjs_4"
                                text.contains("endSession") -> "captcha_rjs_5"
                                text.contains("решена") -> "captcha_rjs_6"
                                else -> "captcha_rjs_${text.take(15).hashCode()}"
                            }
                            updateLog(stableKey, "[КАПЧА RJS] $text", 5, false)
                        }

                        // ═══ WV капча логи от Go: [КАПЧА WBV] со стабильными ключами ═══
                        lineTrim.contains("[КАПЧА] WBV:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] WBV:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()
                            
                            val isErr = text.contains("Ошибка")
                            val stableKey = when {
                                text.contains("Запрос") -> "captcha_wv_step_2" // Step 2 (после создания WV)
                                text.contains("Токен") -> "captcha_wv_step_5"  // Step 5 (перед уничтожением)
                                isErr -> "captcha_wv_err"
                                else -> "captcha_wv_go_other"
                            }
                            updateLog(stableKey, "[КАПЧА WBV] $text", 5, isErr)
                        }

                        lineTrim.contains("Старт") || lineTrim.contains("Ожидайте") -> {
                            updateLog("creds_start", "[ВК] Получение учетных данных...", 2, false)
                            setConnectionPipelineCurrent(ConnectionStep.VK)
                        }
                        lineTrim.contains("Креды получены") ->
                            updateLog("creds_lifetime", lineTrim, 2, false)
                        lineTrim.contains("Креды OK") || lineTrim.contains("Первые креды") -> {
                            updateLog("creds_ok", "[ВК] Учетные данные проверены ✓", 2, false)
                            advanceConnectionPipeline(ConnectionStep.VK, ConnectionStep.WRAP)
                        }
                        lineTrim.contains("Решаю VK Smart Captcha") -> {
                            updateLog("captcha_start", "[КАПЧА] Решение капчи...", 5, false)
                            markConnectionPipelineCaptchaRequired()
                        }
                        lineTrim.contains("Smart Captcha решена") -> {
                            updateLog("captcha_done", "[КАПЧА] Капча решена ✓", 5, false)
                            advanceConnectionPipeline(ConnectionStep.CAPTCHA, ConnectionStep.WRAP)
                        }
                        lineTrim.contains("капча не решена") || lineTrim.contains("ошибка решения капчи") -> {
                            updateLog("captcha_failed", "[КАПЧА] Ошибка решения капчи", 5, true)
                            failConnectionPipeline(ConnectionStep.CAPTCHA)
                        }
                        lineTrim.contains("DNS для VK:") -> {
                            // Не дублируем выбор DNS в ленте — достаточно precheck OK/fail.
                        }
                        lineTrim.contains("[WRAP]") -> {
                            val text = lineTrim.substringAfter("[WRAP]").trim()
                            updateLog("wrap_status", "[WRAP] $text", 1, false)
                            markConnectionPipelineCompleted(ConnectionStep.WRAP)
                            if (connectionPipeline.value.current?.order == ConnectionStep.WRAP.order) {
                                setConnectionPipelineCurrent(ConnectionStep.TURN)
                            }
                        }
                        lineTrim.contains("[TURN]") -> {
                            val text = lineTrim.substringAfter("[TURN]").trim()
                            val turnError = text.contains("Ошибка", true) ||
                                text.contains("не удалось", true) ||
                                text.contains("неполный ответ", true)
                            updateLog("turn_${text.take(32).hashCode()}", "[TURN] $text", 2, turnError)
                            if (turnError) {
                                failConnectionPipeline(ConnectionStep.TURN)
                            } else {
                                markConnectionPipelineCompleted(ConnectionStep.TURN)
                                if ((connectionPipeline.value.current?.order ?: 0) <= ConnectionStep.TURN.order) {
                                    setConnectionPipelineCurrent(ConnectionStep.TURN)
                                }
                            }
                        }
                        lineTrim.contains("Relay:") -> {
                            advanceConnectionPipeline(ConnectionStep.TURN, ConnectionStep.DTLS)
                        }
                        lineTrim.contains("[ПРЯМОЙ]") -> {
                            // Raw/no-DTLS: RTP-obfs AEAD напрямую поверх TURN, без DTLS вообще —
                            // шаг DTLS в пайплайне мгновенно завершается, а не показывает хендшейк,
                            // которого в этом режиме реально нет (см. session.go, ветка NoDTLS/RawMode).
                            advanceConnectionPipeline(ConnectionStep.DTLS, ConnectionStep.WORKERS)
                        }
                        lineTrim.contains("[DTLS] Рукопожатие") -> {
                            updateLog("dtls_start", "[DTLS] Рукопожатие (Handshake)...", 1, false)
                        }
                        lineTrim.contains("DTLS ОК") -> {
                            updateLog("dtls_ok", "[DTLS] Соединение установлено ✓", 1, false)
                            advanceConnectionPipeline(ConnectionStep.DTLS, ConnectionStep.WORKERS)
                        }
                        lineTrim.contains("[READY]") -> {
                            com.wdtt.client.lite.SessionTracker.onReady(System.currentTimeMillis())
                            recoveryFailStreak = 0
                            advanceConnectionPipeline(ConnectionStep.WORKERS, transportPipelineStep())
                        }
                        
                        // Ошибки (в конец). [RAW-DIAG] строки исключены: это диагностика
                        // локальной fd-передачи (recvTunFD и т.п.), не сеть до сервера — их
                        // текст ("connection refused" к unix-сокету go_client<->Android,
                        // "FAILED") ложно триггерил connectionErrorHint() с подсказкой
                        // "Сервер отклонил подключение", хотя сервер тут вообще не при чём.
                        isError && !lineTrim.contains("[RAW-DIAG") -> {
                            val pipeParts = lineTrim.split(" | ", limit = 2)
                            val mainLine = pipeParts[0]
                            val goHint = pipeParts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                            // Формируем уникальный ключ ошибки на основе её типа (группируем по типу ошибки)
                            val errorKey = when {
                                mainLine.contains("lookup login.vk.ru", true) -> "err_vk_dns"
                                mainLine.contains("connection refused", true) -> "err_conn_refused"
                                mainLine.contains("timeout", true) || mainLine.contains("context canceled", true) -> "err_timeout"
                                mainLine.contains("кредов", true) -> "err_creds"
                                mainLine.contains("DTLS", true) -> "err_dtls"
                                mainLine.contains("[TURN]", true) -> "err_turn"
                                mainLine.contains("[ВОРКЕР", true) -> "err_worker"
                                else -> "general_error_" + mainLine.take(15).hashCode()
                            }
                            val errorMessage = when (errorKey) {
                                "err_vk_dns" ->
                                    "[СЕТЬ] DNS до VK недоступен: login.vk.ru — смените DNS в ⚙️ → Сеть"
                                "err_dtls", "err_worker" -> shortenWorkerError(mainLine)
                                else -> mainLine
                            }
                            updateLog(errorKey, errorMessage, 99, true)
                            val hint = goHint ?: connectionErrorHint(mainLine)
                            if (hint != null) {
                                updateLog("${errorKey}_hint", "[ПОДСКАЗКА] $hint", 99, true)
                            }
                            if (errorKey == "err_vk_dns") {
                                failConnectionPipeline(ConnectionStep.DNS)
                                updateLog(
                                    "go_dns_tip",
                                    "[СЕТЬ] Откройте ⚙️ → Сеть и выберите другой DNS (Яндекс / Cloudflare / Google / Свой)",
                                    99,
                                    true
                                )
                            } else if (errorKey == "err_dtls" || errorKey == "err_worker" || errorKey == "err_timeout") {
                                failConnectionPipeline(ConnectionStep.DTLS)
                            }
                        }
                    }

                    // Go sees no packets from the phone's WireGuard while the transport is
                    // up (stuck interface after a network switch): restart the interface.
                    if (line.contains("anonymous calls are disabled") && !anonDisabledHandled) {
                        anonDisabledHandled = true
                        handleAnonymousCallsDisabled()
                    }
                    if (line.contains("VK_TEAMS_UNAVAILABLE") && !teamsUnavailableHandled) {
                        teamsUnavailableHandled = true
                        handleTeamsUnavailable()
                    }
                    if (line.contains("[RAW] Сервер не выдал настройки RAW")) {
                        handleNoRawConfig()
                    }
                    if (line.contains("[WG] Локальный WireGuard молчит")) {
                        updateLog("wg_silent", "[VPN] WireGuard не отвечал — перезапускаю VPN-интерфейс", 1, false)
                        reloadWireGuard()
                    }

                    // 3. Обработка конфига (Скрываем от пользователя)
                    if (line.contains("╔") && line.contains("WireGuard")) {
                        collectingConfig = true
                        configBuilder.clear()
                        setConnectionPipelineCurrent(transportPipelineStep())
                        return@forEachLine
                    } else if (line.contains("╔") && line.contains("RAW Конфиг")) {
                        collectingRawConfig = true
                        rawConfigBuilder.clear()
                        setConnectionPipelineCurrent(transportPipelineStep())
                        return@forEachLine
                    } else if (collectingRawConfig) {
                        if (line.contains("╚")) {
                            collectingRawConfig = false
                            val raw = rawConfigBuilder.toString().trim()
                            // Строки вида "IP = 10.70.x.y", "DNS = ...", "MTU = ..."
                            val fields = raw.lines().associate { l ->
                                val (k, v) = l.split("=", limit = 2).map { it.trim() }.let {
                                    (it.getOrElse(0) { "" }) to (it.getOrElse(1) { "" })
                                }
                                k to v
                            }
                            val ip = fields["IP"].orEmpty()
                            val dnsCsv = fields["DNS"].orEmpty()
                            val mtu = fields["MTU"]?.toIntOrNull() ?: 1280
                            val rawParams = currentParams
                            val rawCtx = lastContext?.get()
                            if (ip.isEmpty() || rawCtx == null) {
                                failConnectionPipeline(ConnectionStep.RAW)
                                updateLog("rawtun_conf_error", "[RAW] Некорректный конфиг от сервера или нет контекста", 99, true)
                            } else {
                                sessionConnected = true
                                scope.launch(Dispatchers.Main) {
                                    try {
                                        RawTunEngine.start(rawCtx, ip, dnsCsv, mtu, rawTunSockName)
                                        markConnectionPipelineCompleted(ConnectionStep.RAW)
                                        finishConnectionPipeline()
                                        stats.value = "RAW $ip"
                                    } catch (e: Exception) {
                                        failConnectionPipeline(ConnectionStep.RAW)
                                        val msg = "Ошибка запуска raw-VPN: ${e.readableMessage()}"
                                        updateLog("rawtun_start_error", msg, 99, true)
                                        lastFatalError.value = msg
                                    }
                                }
                            }
                        } else if (line.contains("║")) {
                            val content = line.replace("║", "").trim()
                            if (content.isNotEmpty()) {
                                rawConfigBuilder.appendLine(content)
                            }
                        }
                        return@forEachLine
                    } else if (lineTrim.contains("[SOCKS] listening")) {
                        val isRaw = currentParams?.isRawTunMode == true
                        updateLog(
                            "socks_ready",
                            "[SOCKS] listening ${currentParams?.socksListenAddress ?: lineTrim.substringAfter("listening").trim()}",
                            1,
                            false
                        )
                        // Raw использует тот же локальный Go-listener (userspace WG/
                        // SOCKS-обвязка), что и настоящий SOCKS5-режим, но это не
                        // финальный шаг для Raw — дальше идёт RAW-конфиг (см. блок
                        // collectingRawConfig выше), поэтому здесь его не завершаем.
                        if (!isRaw) {
                            markConnectionPipelineCompleted(ConnectionStep.SOCKS)
                            finishConnectionPipeline()
                        }
                        stats.value = if (isRaw) {
                            "Ожидание данных..."
                        } else {
                            currentParams?.socksListenAddress?.let { "SOCKS $it" } ?: "SOCKS активен"
                        }
                        return@forEachLine
                    } else if (lineTrim.contains("[SOCKS] Ошибка") || lineTrim.contains("[SOCKS] Сервер остановлен")) {
                        failConnectionPipeline(transportPipelineStep())
                        updateLog("socks_error", lineTrim, 99, true)
                        return@forEachLine
                    } else if (collectingConfig) {
                        if (line.contains("╚")) {
                            collectingConfig = false
                            val configStr = configBuilder.toString().trim()
                            config.value = configStr
                            sessionConnected = true

                            if (currentParams?.isSocksMode == true || bridgeActive) {
                                // Userspace WG + SOCKS поднимает Go; Android VPN не трогаем.
                                // (The bridge too: Go keeps WireGuard inside, the TUN comes from the RAW box.)
                                updateLog("socks_wg_conf", "[SOCKS] Конфиг получен, ждём локальный прокси…", 1, false)
                            } else {
                                scope.launch(Dispatchers.Main) {
                                    try {
                                        val keepExisting = keepWireGuardOnNextConfig &&
                                            preservedWireGuardConfig == configStr &&
                                            wgHelper?.watchdogState() == WireGuardHelper.WatchdogState.UP
                                        keepWireGuardOnNextConfig = false
                                        preservedWireGuardConfig = null
                                        if (!keepExisting) {
                                            wgHelper?.startTunnel(configStr)
                                        } else {
                                            updateLog("network_wg_kept", "[VPN] WireGuard-интерфейс сохранён при перезапуске транспорта", 1, false)
                                        }
                                        lastVpnStartError = null
                                        markConnectionPipelineCompleted(ConnectionStep.VPN)
                                        finishConnectionPipeline()
                                    } catch (e: Exception) {
                                        failConnectionPipeline(ConnectionStep.VPN)
                                        val msg = "Ошибка запуска VPN: ${e.readableMessage()}"
                                        updateLog("vpn_start_error", msg, 99, true)
                                        lastFatalError.value = msg
                                        lastVpnStartError = e.readableMessage()
                                        // 2.2.0: VPN-интерфейса нет совсем — не держим клиент вхолостую
                                        // (журнал 11.12: 5 ч без VPN, потоки заняты, перезапуски «не поднялся»).
                                        if (wgHelper?.watchdogState() != WireGuardHelper.WatchdogState.UP) {
                                            lastContext?.get()?.let { NotificationHelper.notifyVpnFailed(it.applicationContext, e.readableMessage()) }
                                            handleCriticalError("VPN не запущен: ${e.readableMessage()}")
                                        }
                                    }
                                }
                            }
                        } else if (line.contains("║")) {
                            val content = line.replace("║", "").trim()
                            if (content.isNotEmpty()) {
                                configBuilder.appendLine(content)
                            }
                        }
                        return@forEachLine
                    } else if (lineTrim.isNotEmpty() && !lineTrim.contains("ВОРКЕР") && !lineTrim.contains("ПИНГ") && !lineTrim.contains("Байт/сек")) {
                        // Если строка вообще ни подо что не подошла (например, panic или linker error)
                        // [RAW-DIAG] из go_client (см. rawDiagf в go_client/raw_diag.go) — в обычном
                        // (не подробном) режиме в UI-лог НЕ идут, только в logcat (см. ниже), иначе
                        // экран логов забивается десятками технических строк на каждое подключение.
                        // Реальный "немой зависон" всё равно будет виден: recvTunFD/readLoop таймауты
                        // в итоге приводят к isError-строкам (FATAL_AUTH, таймауты пайплайна и т.п.),
                        // которые показываются всегда независимо от режима.
                        val isRawDiag = lineTrim.contains("[RAW-DIAG")
                        if (isRawDiag) {
                            // go_client's stdout не идёт через android.util.Log сам по
                            // себе — без явного вызова здесь эти строки были бы видны
                            // только в UI-логе приложения, но не в реальном logcat,
                            // который тянет кнопка "Поделиться" на экране логов.
                            if (isError) android.util.Log.w("Go", lineTrim) else android.util.Log.i("Go", lineTrim)
                        }
                        if (isDetailedLogsEnabled || isError) {
                            updateLog("go_unhandled_${lineTrim.hashCode()}", "[Go] $lineTrim", 3, isError)
                        }
                    }
                } } finally { parsingGoLine.set(false) }
            } catch (e: Exception) {
                if (!transportRestartInProgress) {
                    updateLog("sys_error", "Процесс остановлен: ${e.message}", -1, true)
                }
            } finally {
                // 2.2.22: клиент упал посреди работающей сессии (например, не нашёл адрес
                // сервера после смены сети) — мягкий повтор, а не конец сессии.
                var softRetryReason: String? = null
                // Если процесс умер сам, ловим код выхода
                try {
                    val exitCode = observedProcess.exitValue()
                    com.wdtt.client.lite.RawLog.marker("клиент завершился, код $exitCode")
                    if (exitCode != 0 && !transportRestartInProgress) {
                        updateLog("sys_exit", "Процесс крашнулся с кодом $exitCode", 99, true)
                        if (running.value && currentParams != null) softRetryReason = "клиент завершился с кодом $exitCode"
                    }
                } catch (_: IllegalThreadStateException) {
                    if (!transportRestartInProgress) {
                        observedProcess.destroy()
                    }
                }
                if (process === observedProcess) {
                    process = null
                    interruptDiagnostics()
                    if (!transportRestartInProgress) {
                        softRetryReason?.let { handleSwitchingStartFailed(it) } ?: markRunning(false)
                    }
                }
            }
        }
    }

    private fun onDiagnosticsEvent(line: String) {
        val next = ConnectionDiagnostics.apply(diagnostics.value, line) ?: return
        diagnostics.value = next
        if (next.running || next.verdict == null) return
        // Сервер прямо ответил, что пароль не подходит, — воркеры будут
        // биться впустую. Останавливаемся с понятной причиной.
        if (next.isFatalPasswordVerdict && activeWorkers.value <= 0) {
            handleCriticalError("\uD83D\uDD12 ${next.verdict.title}. Воркеры остановлены.")
        }
    }

    private fun logDiagnosticsLine(line: String) {
        val text = line.removePrefix("[ДИАГ]").trim()
        val key = when {
            text.startsWith("═") -> "diag_head"
            text.startsWith("Итог:") -> "diag_result"
            else -> "diag_" + text.drop(2).substringBefore(':').trim().hashCode()
        }
        val isError = text.startsWith("✗") ||
            (key == "diag_result" && diagnostics.value.verdict?.severity == DiagSeverity.ERROR)
        updateLog(key, "[ДИАГ] $text", 3, isError)
    }

    /**
     * Запустить проверку соединения. Если Go-процесс работает — сразу (через
     * файл-триггер); если нет — вернёт false, и проверка стартует вместе со
     * следующим подключением.
     */
    fun requestDiagnostics(): Boolean {
        val proc = process
        val trigger = diagTriggerFile
        if (proc != null && proc.isAlive && trigger != null) {
            val ok = runCatching { trigger.writeText("1") }.isSuccess
            if (ok) diagnostics.value = diagnostics.value.copy(requested = true)
            return ok
        }
        pendingManualDiag = true
        diagnostics.value = DiagnosticsState(requested = true)
        return false
    }

    /** Go-процесс ушёл посреди проверки — события `end` уже не будет. */
    private fun interruptDiagnostics() {
        pendingManualDiag = false
        val d = diagnostics.value
        if (!d.running && !d.requested) return
        diagnostics.value = if (d.steps.isEmpty() && d.verdict == null) {
            DiagnosticsState()
        } else {
            d.copy(
                running = false,
                requested = false,
                finishedAtMs = System.currentTimeMillis(),
                steps = d.steps.map {
                    if (it.state == DiagStepState.RUNNING) it.copy(state = DiagStepState.SKIP, text = "прервано") else it
                },
            )
        }
    }

    fun dismissDiagnostics() {
        if (diagnostics.value.running) return
        pendingManualDiag = false
        diagnostics.value = DiagnosticsState()
    }

    /** Причина остановки для итога сессии; ставят TunnelControl.logStop и handleCriticalError. */
    @Volatile var lastStopReason: String? = null

    private fun handleCriticalError(message: String) {
        lastStopReason = message
        com.wdtt.client.lite.RawLog.marker("приложение остановило туннель: $message")
        lastFatalError.value = message.removePrefix("\uD83D\uDD12 ").removeSuffix(" Воркеры остановлены.")
        updateLog("circuit_breaker", "[СТОП] $message", -1, true)
        stop()
    }

    private fun handleHashError() {
        val params = currentParams ?: return
        val context = lastContext?.get() ?: return

        currentHashErrorCount = 0
        forceRegenerateUA = true // Перегенерируем UA при следующих ошибках

        if (params.secondaryVkHash.isNotEmpty() && activeHashIndex == 0) {
            updateLog("hash_switch", "Основной хеш мертв. Переключение на запасной...", 50, true)
            activeHashIndex = 1
            stopOnlyProcess("основной хеш не работает, переключение на запасной")
            start(context, params, isSwitching = true)
        } else {
            val msg = if (activeHashIndex == 1) "Запасной хеш тоже мертв. Отключение." else "Хеш умер, запасного нет. Отключение."
            handleCriticalError(msg)
        }
    }

    // ==================== WATCHDOG ====================
    // Проверяет, жив ли Go-процесс. Если умер — перезапускает.
    // Если процесс жив, но 0 воркеров уже 30 сек — тоже перезапуск (зомби).
    private val FROZEN_REPORT_MS = 60_000L
    @Volatile private var noInternetLogged = false
    /** elapsedRealtime последнего тика сторожа (0 — сторож только запущен). */
    @Volatile private var lastAliveTickMs = 0L
    /** Экран на прошлом тике сторожа: заморозка началась при нём (2.2.8). */
    @Volatile private var lastAliveTickScreenOn = true

    /**
     * Тик раз в 5 с. Большой пробел между тиками — система замораживала
     * приложение (журнал 09.12, 21:48–21:54: 6 минут ни строки при включённом
     * экране и 12% батареи). Пишем, сколько и при каком состоянии телефона.
     */
    private fun noteAliveTick(context: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastAliveTickMs
        lastAliveTickMs = now
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        val screenWasOn = lastAliveTickScreenOn
        val screenNowOn = pm?.isInteractive == true
        lastAliveTickScreenOn = screenNowOn
        if (prev == 0L || now - prev < FROZEN_REPORT_MS) return
        val bm = context.getSystemService(android.os.BatteryManager::class.java)
        val pct = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        // Журнал vivo 12.12, 05:33: «экран вкл», хотя заморозка шла при выключенном.
        val screen = when {
            screenWasOn == screenNowOn -> if (screenNowOn) "экран вкл" else "экран выкл"
            screenNowOn -> "экран был выкл, включили в конце"
            else -> "экран был вкл, выключили"
        }
        val saver = if (pm?.isPowerSaveMode == true) ", энергосбережение ВКЛЮЧЕНО" else ""
        val idle = if (pm?.isDeviceIdleMode == true) ", режим сна (Doze)" else ""
        com.wdtt.client.lite.RawLog.add(
            "[СИСТЕМА] Приложение было заморожено ${(now - prev) / 1000} с ($screen, батарея $pct%$saver$idle) — в это время VPN не работал"
        )
    }

    private fun startWatchdog(context: Context, params: TunnelParams) {
        watchdogJob?.cancel()
        lastAliveTickMs = 0L
        val appCtx = context.applicationContext
        watchdogJob = scope.launch {
            var zeroWorkersSince = 0L
            var passwordChecked = false
            delay(10_000) // Даём 10 сек на старт
            while (isActive && running.value) {
                noteAliveTick(appCtx)
                val proc = process
                if (proc == null || !proc.isAlive) {
                    // Go-процесс мёртв! применяем экспоненциальный бэкофф перед перезапуском
                    val backoffMs = min(maxRestartBackoffSec * 1000L, (1000.0 * 2.0.pow(restartAttempts.toDouble())).toLong())
                    updateLog("watchdog", "⚠ Процесс упал. Перезапуск... (попытка ${restartAttempts + 1}, задержка ${backoffMs / 1000}s)", 50, true)
                    activeWorkers.value = 0
                    forceRegenerateUA = true
                    delay(backoffMs)
                    if (running.value) {
                        restartAttempts = (restartAttempts + 1).coerceAtMost(6)
                        reconnectAll("процесс упал")
                    }
                    return@launch // startWatchdog будет перезапущен из start()
                }

                // Детекция зомби: процесс жив, но 0 воркеров
                val workers = activeWorkers.value
                if (workers > 0 && lastStatsReceivedAtMs > 0L &&
                    System.currentTimeMillis() - lastStatsReceivedAtMs > (if (statsSlow) LINK_SILENT_SLEEP_MS else LINK_SILENT_MS) && !transportRestartInProgress
                ) {
                    linkProblem.value = "Нет ответа от сервера, восстанавливаю…"
                }
                if (workers <= 0) {
                    if (zeroWorkersSince == 0L) {
                        zeroWorkersSince = System.currentTimeMillis()
                    } else if (
                        !passwordChecked &&
                        wrapAuthTimeoutCount >= 3 &&
                        processStartedAtMs > 0L &&
                        System.currentTimeMillis() - processStartedAtMs > 30_000 &&
                        lastActiveAtMs == 0L &&
                        // Сервер молчит после перезапуска — ждём, а не выключаем VPN (журнал 24.12, 17:47).
                        !sessionConnected &&
                        !ManlCaptchaWebViewManager.isCaptchaPending
                    ) {
                        // 2.2.43: молчащий сервер выглядит так же, как неверный пароль
                        // (WRAP не расшифрован). Останавливаемся, только если сервер сам отказал.
                        passwordChecked = true
                        if (diagnostics.value.isFatalPasswordVerdict ||
                            com.wdtt.client.lite.ProfileStatusClient.check(appCtx, params.peer, params.connectionPassword) ==
                            com.wdtt.client.lite.ProfileStatusClient.Check.Rejected
                        ) {
                            handleCriticalError("\uD83D\uDD12 Сервер не принял пароль подключения, или срок подписки истёк. Воркеры остановлены.")
                            return@launch
                        }
                        com.wdtt.client.lite.RawLog.add("[КЛИЕНТ] Сервер не отвечает, но пароль не отклонён — продолжаю попытки")
                    } else if (System.currentTimeMillis() - zeroWorkersSince > 90_000 && !ManlCaptchaWebViewManager.isCaptchaPending) {
                        // Нет интернета и мимо VPN — перезапуск ничего не даст, а на
                        // перезапуске без DNS раньше выключался VPN. Ждём, проверяя
                        // раз в 30 с; клиент сам поднимет потоки, когда сеть оживёт.
                        if (!com.wdtt.client.lite.InternetCheck.direct()) {
                            if (!noInternetLogged) {
                                noInternetLogged = true
                                com.wdtt.client.lite.RawLog.add(
                                    "[СЕТЬ] Интернета нет: сеть подключена, но не пропускает трафик (VK, Яндекс молчат). Клиент ждёт, проверяю раз в 30 с"
                                )
                            }
                            linkProblem.value = "Нет интернета, жду…"
                            zeroWorkersSince = System.currentTimeMillis() - 60_000L
                        } else {
                            if (noInternetLogged) {
                                noInternetLogged = false
                                com.wdtt.client.lite.RawLog.add("[СЕТЬ] Интернет вернулся — перезапускаю потоки")
                            }
                            updateLog("watchdog", "⚠ Зомби-процесс (0 воркеров 90с). Перезапуск...", 50, true)
                            forceRegenerateUA = true
                            reconnectAll("зомби-процесс", preserveVpn = true)
                            return@launch
                        }
                    }
                } else {
                    zeroWorkersSince = 0L
                    if (noInternetLogged) {
                        noInternetLogged = false
                        com.wdtt.client.lite.RawLog.add("[СЕТЬ] Интернет вернулся — потоки поднялись")
                    }
                    // Успешная активность — сбрасываем счётчик попыток рестарта
                    restartAttempts = 0

                    val now = System.currentTimeMillis()
                    if (
                        processStartedAtMs > 0L &&
                        now - processStartedAtMs > HEALTH_CHECK_GRACE_MS &&
                        lastStatsReceivedAtMs > 0L &&
                        now - lastStatsReceivedAtMs > STALE_STATS_MS &&
                        !ManlCaptchaWebViewManager.isCaptchaPending
                    ) {
                        updateLog(
                            "health_stale",
                            "⚠ Нет статистики от воркеров ${STALE_STATS_MS / 1000}с — переподключение...",
                            50,
                            true
                        )
                        reconnectAll("зависшее соединение")
                        return@launch
                    }
                }

                // 2.2.24: screen off — check three times less often.
                delay(if (statsSlow) 15_000 else 5_000)
            }
        }
    }

    /**
     * New power while connected: the tunnel restarts its streams with the new count,
     * the VPN stays up.
     */
    @Volatile private var powerChangeJob: Job? = null
    @Volatile private var powerAppliedWorkers = 0

    /** Transport restarts since the app started (energy stats). */
    @Volatile var reconnectCount = 0L
        private set

    /** Elapsed-realtime of the last transport restart of any kind (for «Авто»). */
    @Volatile var lastRestartElapsedMs = 0L
        private set

    /** Новая мощность без своего перезапуска: вызывающий перезапустит транспорт сам. */
    fun presetWorkers(workers: Int) {
        idleParked = false
        currentParams = currentParams?.copy(workersPerHash = workers)
    }

    /** [force] — нажатие кнопки мощности: переподключаемся, даже если число потоков не изменилось. */
    fun changeWorkers(workers: Int, force: Boolean = false) {
        // Выбор пользователя важнее экономии: урезание забываем.
        idleParked = false
        val p = currentParams ?: return
        if (!running.value || (!force && p.workersPerHash == workers)) return
        if (force) powerAppliedWorkers = -1
        else if (powerChangeJob?.isActive != true) powerAppliedWorkers = p.workersPerHash
        currentParams = p.copy(workersPerHash = workers)
        // VLESS / VMess / Trojan / Shadowsocks: one Xray connection, no VK streams.
        if (com.wdtt.client.lite.ProxyLinks.isProxyLink(p.connectionPassword)) return
        com.wdtt.client.lite.RawLog.add("[POWER] streams ${p.workersPerHash} → $workers while connected")
        // Ползунок двигают быстро: 9 → 18 → 162 → 9 за две секунды давали четыре
        // перезапуска подряд, клиент не успевал завершиться (журнал 10.12, 00:12).
        // Применяем последнее значение через 2,5 с после последнего изменения.
        lastRestartElapsedMs = android.os.SystemClock.elapsedRealtime()
        powerChangeJob?.cancel()
        powerChangeJob = scope.launch {
            delay(2_500)
            val now = currentParams ?: return@launch
            if (now.workersPerHash == powerAppliedWorkers) {
                com.wdtt.client.lite.RawLog.add("[POWER] мощность вернули как была (${now.workersPerHash}) — не перезапускаю")
                return@launch
            }
            reconnectAll("смена мощности", force = true, preserveVpn = true)
        }
    }

    /**
     * 2.2.43: [MAX_FAILED_RECOVERIES] перезапусков подряд без готового потока — сервер
     * лежит. VPN не выключаем (журнал 25.12: до утра без связи), а повторяем раз в 5 мин.
     */
    private fun slowRecovery(context: Context, params: TunnelParams, reason: String, preserveVpn: Boolean) {
        recoveryFailStreak = MAX_FAILED_RECOVERIES - 1
        linkProblem.value = "Сервер не отвечает. Повтор через ${SLOW_RECOVERY_MS / 60_000} мин"
        com.wdtt.client.lite.RawLog.add(
            "[КЛИЕНТ] $MAX_FAILED_RECOVERIES попыток восстановления подряд без готового потока — VPN не выключаю, повтор через ${SLOW_RECOVERY_MS / 60_000} мин"
        )
        reconnectRetryJob?.cancel()
        reconnectRetryJob = scope.launch {
            delay(SLOW_RECOVERY_MS)
            if (currentParams == null) return@launch
            if (activeWorkers.value > 0) {
                // Клиент поднялся сам; сторож завершился перед этой паузой.
                startWatchdog(context, params)
            } else {
                reconnectAll(reason, force = true, preserveVpn = preserveVpn)
            }
        }
    }

    fun restartTransport(reason: String = "смена сети", force: Boolean = false) {
        reconnectAll(reason, force = force, preserveVpn = true)
    }

    fun isRawTunModeActive(): Boolean = currentParams?.isRawTunMode == true

    fun hasRecentTransportActivity(maxAgeMs: Long = 25_000L): Boolean {
        val now = System.currentTimeMillis()
        return running.value &&
            activeWorkers.value > 0 &&
            lastStatsReceivedAtMs > 0L &&
            now - lastStatsReceivedAtMs <= maxAgeMs
    }

    fun hasDownlinkTrafficSince(sinceMs: Long): Boolean = lastDownlinkChangedAtMs >= sinceMs

    fun hasHealthyRestartSince(sinceMs: Long, unansweredGraceMs: Long = 10_000L): Boolean {
        val now = System.currentTimeMillis()
        val transportReady = running.value &&
            activeWorkers.value > 0 &&
            lastActiveAtMs >= sinceMs &&
            lastStatsReceivedAtMs >= sinceMs
        if (!transportReady) return false
        val unansweredTraffic = lastUplinkChangedAtMs >= sinceMs &&
            lastDownlinkChangedAtMs < lastUplinkChangedAtMs &&
            now - lastUplinkChangedAtMs >= unansweredGraceMs
        return !unansweredTraffic
    }

    fun reconnectAll(reason: String, force: Boolean = false, preserveVpn: Boolean = false) {
        val params = currentParams ?: return
        val context = lastContext?.get() ?: return

        scope.launch {
            reconnectMutex.withLock {
                val now = System.currentTimeMillis()
                if (!force && now - lastReconnectAtMs < MIN_RECONNECT_INTERVAL_MS) {
                    updateLog("reconnect_skip", "Переподключение уже выполняется…", 50, false)
                    return@launch
                }
                lastReconnectAtMs = now
                lastRestartElapsedMs = android.os.SystemClock.elapsedRealtime()
                reconnectCount++
                // 2.2.21: 10 перезапусков подряд, и ни один поток так и не стал готов —
                // дальше пробуем редко, чтобы не тратить батарею.
                if (++recoveryFailStreak > MAX_FAILED_RECOVERIES) {
                    // 2.2.22: без интернета (звонок, сеть без трафика) не останавливаемся —
                    // повторяем, пока сеть не оживёт; реже — только если интернет есть.
                    if (com.wdtt.client.lite.InternetCheck.direct()) {
                        slowRecovery(context, params, reason, preserveVpn)
                        return@launch
                    }
                    recoveryFailStreak = MAX_FAILED_RECOVERIES
                    com.wdtt.client.lite.RawLog.add("[СЕТЬ] Интернета нет — попытка восстановления не засчитана, повторяю")
                }

                isReconnecting.value = true
                linkProblem.value = null
                transportRestartInProgress = true
                preserveVpnDuringReconnect = preserveVpn
                reconnectRetryJob?.cancel()
                updateLog("reconnect", "🔄 Переподключение ($reason)...", 50, false)
                com.wdtt.client.lite.RawLog.add(
                    "[КЛИЕНТ] Переподключение: $reason" + if (preserveVpn) " (VPN остаётся)" else " (VPN пересоздаётся)"
                )
                try {
                    val previousWireGuardConfig = config.value?.trim()
                    keepWireGuardOnNextConfig = false
                    preservedWireGuardConfig = null
                    withContext(Dispatchers.IO) {
                        ensureTransportStopped(params.port, "переподключение ($reason)")
                        if (params.isRawTunMode) {
                            if (preserveVpn) {
                                RawTunEngine.prepareForTransportRestart()
                            } else {
                                RawTunEngine.prepareForReconnect()
                            }
                        } else if (!params.isSocksMode) {
                            if (preserveVpn) {
                                keepWireGuardOnNextConfig = true
                                preservedWireGuardConfig = previousWireGuardConfig
                            } else {
                                keepWireGuardOnNextConfig = false
                                preservedWireGuardConfig = null
                                wgHelper?.stopTunnel()
                            }
                        }
                    }
                    activeWorkers.value = 0
                    processStartedAtMs = 0L
                    lastActiveAtMs = 0L
                    lastStatsReceivedAtMs = 0L
                    resetTransportTrafficHealth()
                    downReason = reason
                    markRunning(false)
                    config.value = null
                    start(context, params, isSwitching = true)
                    startJob?.join()
                    if (currentParams == null) return@withLock
                    if (process == null) {
                        // start() вышел, не запустив клиента, и не сказал почему.
                        if (!running.value || reconnectRetryJob?.isActive != true) {
                            handleSwitchingStartFailed("клиент не запустился")
                        }
                        return@withLock
                    }
                    reconnectRetryStreak = 0
                    if (params.isRawTunMode) {
                        awaitRawTunReady()
                    } else if (!params.isSocksMode) {
                        awaitWireGuardReady()
                    }
                } catch (e: CancellationException) {
                    transportRestartInProgress = false
                    throw e
                } catch (e: Exception) {
                    handleSwitchingStartFailed(e.message ?: e::class.java.simpleName)
                } finally {
                    preserveVpnDuringReconnect = false
                    transportRestartInProgress = false
                    isReconnecting.value = false
                }
            }
        }
    }

    fun pause(reason: String = "Нет сети, жду её появления…") {
        if (!running.value) return
        linkProblem.value = reason
        com.wdtt.client.lite.SessionTracker.onDown(System.currentTimeMillis(), "пауза: ${reason.trimEnd('…', '.')}")
        killProcess("пауза — $reason") // Не ставим running=false, чтоб сервис не умер
        activeWorkers.value = 0
    }

    fun resume() {
        restartTransport("сеть появилась", force = true)
    }

    private fun resetTransportTrafficHealth() {
        lastUplinkMb = 0.0
        lastDownlinkMb = 0.0
        lastUplinkChangedAtMs = 0L
        lastDownlinkChangedAtMs = 0L
    }

    private suspend fun awaitRawTunReady(timeoutMs: Long = 20_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (RawTunEngine.running) return
            val proc = process
            if (proc == null || !proc.isAlive) {
                error("RAW: go_client завершился до подъёма TUN")
            }
            delay(100)
        }
        error("RAW TUN не поднялся за ${timeoutMs / 1000} с")
    }

    private suspend fun awaitWireGuardReady(timeoutMs: Long = 20_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (wgHelper?.watchdogState()) {
                WireGuardHelper.WatchdogState.UP,
                WireGuardHelper.WatchdogState.DISABLED_BY_EMPTY_WHITELIST -> return
                else -> Unit
            }
            val proc = process
            if (proc == null || !proc.isAlive) {
                error("WireGuard: go_client завершился до подъёма VPN")
            }
            delay(100)
        }
        error("WireGuard VPN не поднялся за ${timeoutMs / 1000} с" + (lastVpnStartError?.let { ": $it" } ?: ""))
    }

    // Убивает процесс без изменения running
    private fun killProcess(reason: String) {
        watchdogJob?.cancel()
        readerJob?.cancel()
        stopGoProcessGracefully(reason)
    }

    /** [reason] goes to the log before STOP: a STOP without a reason cannot be explained later. */
    private fun stopGoProcessGracefully(reason: String) {
        val proc = process
        process = null
        if (proc == null) return
        com.wdtt.client.lite.RawLog.add("[КЛИЕНТ] Остановка клиента: $reason")
        try {
            proc.outputStream.write("STOP\n".toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        } catch (_: Exception) {
        }
        try {
            proc.waitFor(400, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
        if (proc.isAlive) {
            try {
                proc.destroy()
            } catch (_: Exception) {
            }
            try {
                proc.waitFor(800, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }
        if (proc.isAlive) {
            try {
                proc.destroyForcibly()
            } catch (_: Exception) {
            }
            try {
                proc.waitFor(1500, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }
        // The output reader is cancelled before the process exits, so its own
        // "exited" marker is often lost; record the outcome here.
        // isAlive остаётся true, пока Android не «соберёт» процесс, хотя он уже
        // мёртв (зомби). Смотрим в /proc: нет процесса или состояние Z — завершился.
        val pid = processPid(proc)
        val state = if (proc.isAlive && pid > 0) procState(pid) else null
        if (proc.isAlive && pid > 0 && state != null && state != 'Z') {
            runCatching { android.os.Process.killProcess(pid) }
        }
        com.wdtt.client.lite.RawLog.marker(
            when {
                !proc.isAlive -> "клиент остановлен, код ${runCatching { proc.exitValue() }.getOrDefault(-1)}"
                pid > 0 && (state == null || state == 'Z') -> "клиент остановлен (процесс уже завершён, система его ещё не убрала)"
                else -> "клиент не завершился после остановки (состояние ${state ?: '?'}, добит повторно)"
            }
        )
    }

    private fun processPid(proc: Process): Int = runCatching {
        proc.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(proc)
    }.getOrDefault(-1)

    /** Состояние процесса из /proc/<pid>/stat (R, S, D, Z…), null — процесса нет. */
    private fun procState(pid: Int): Char? = runCatching {
        val text = File("/proc/$pid/stat").readText()
        text[text.lastIndexOf(')') + 2]
    }.getOrNull()

    private fun canBindUdpPort(port: Int): Boolean {
        return try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun waitForUdpPortFree(port: Int, timeoutMs: Long = 6000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (canBindUdpPort(port)) return
            delay(100)
        }
        updateLog(
            "port_wait_warn",
            "Порт $port занят дольше обычного, пробуем запуск…",
            50,
            true
        )
    }

    private suspend fun ensureTransportStopped(port: Int, reason: String) {
        killProcess(reason)
        waitForUdpPortFree(port)
    }

    private fun saveRemainingTraffic() {
        val id = activeProfileId
        val total = lastSessionTrafficMb
        val saved = lastSavedTrafficMb
        val diff = total - saved
        val context = lastContext?.get()
        if (id.isNotEmpty() && diff > 0.0 && context != null) {
            val appContext = context.applicationContext
            scope.launch {
                try {
                    ProfilesStore(appContext).incrementProfileTraffic(id, diff)
                } catch (_: Exception) {}
            }
        }
        activeProfileId = ""
        lastSavedTrafficMb = 0.0
        lastSessionTrafficMb = 0.0
    }

    private fun stopOnlyProcess(reason: String) {
        saveRemainingTraffic()
        killProcess(reason)
        markRunning(false)
        isConnecting.value = false
    }

    private fun log(message: String) {
        updateLog("internal_${message.hashCode()}", message, 50, false)
    }

    fun stop(force: Boolean = false) {
        if (!force && isConnecting.value && !running.value) {
            val age = System.currentTimeMillis() - connectingStartedAtMs
            if (age in 0 until CONNECT_STOP_GRACE_MS) {
                android.util.Log.w("WDTT", "Ignoring STOP during connect grace (${age}ms)")
                return
            }
        }
        saveRemainingTraffic()
        com.wdtt.client.lite.SessionSummary.end(lastStopReason)
        lastContext?.get()?.let { ctx -> runCatching { com.wdtt.client.lite.FailureReport.onStopped(ctx, lastStopReason) } }
        lastStopReason = null
        idleParked = false
        startJob?.cancel()
        startJob = null
        try {
            VkAuthWebViewManager.notifyCancelled()
        } catch (_: Exception) {
        }
        // Мгновенно отражаем "выключено" в UI — кнопка не должна казаться
        // зависшей, пока где-то внутри backend.setState()/RawTunEngine.stop()
        // или stopGoProcessGracefully() (до 2.7с синхронных waitFor на
        // SIGTERM/SIGKILL, если Go-процесс не отвечает на STOP) идёт
        // медленный (или подвисший) системный вызов. Реальный teardown уходит
        // в фоновую корутину (stopJob); следующий start() дожидается именно
        // stopJob, а не блокирует вызывающий (обычно главный) поток.
        watchdogJob?.cancel()
        readerJob?.cancel()
        markRunning(false)
        isConnecting.value = false
        activeWorkers.value = 0
        interruptDiagnostics()
        // При ошибке шага оставляем схему с крестиком; иначе прячем.
        if (connectionPipeline.value.failed == null) {
            hideConnectionPipeline()
        } else {
            cancelPipelineStepTimeout()
        }
        ManlCaptchaWebViewManager.cancelCaptcha()

        val paramsSnapshot = currentParams
        val wgHelperSnapshot = wgHelper
        currentParams = null
        stopJob = scope.launch(Dispatchers.IO) {
            runCatching { stopGoProcessGracefully("туннель выключен") }
            if (paramsSnapshot?.isRawTunMode == true) {
                val ctx = lastContext?.get()
                if (ctx != null) {
                    runCatching { RawTunEngine.stop(ctx) }
                }
            }
            runCatching { wgHelperSnapshot?.stopTunnel() }
        }
    }

    /** Режим работающего туннеля (vpn / rawtun / socks) или null, если туннеля нет. */
    fun currentConnectionMode(): String? =
        currentParams?.connectionMode?.let { SettingsStore.normalizeConnectionMode(it) }

    @Volatile private var anonDisabledHandled = false

    /**
     * VK closed anonymous joining of calls («Call requires auth: anonymous calls are
     * disabled», 960 / 9005): nothing connects anonymously any more. Signed in to VK:
     * switch to joining with the account and reconnect. Not signed in: stop with a
     * clear message instead of retrying forever.
     */
    private fun handleAnonymousCallsDisabled() {
        val ctx = lastContext?.get()?.applicationContext ?: return
        scope.launch {
            val signedIn = withContext(Dispatchers.Main) { com.wdtt.client.vkauth.VkSession.hasSessionCookie() }
            if (signedIn) {
                SettingsStore(ctx).saveVkAuthMode("account")
                updateLog("vk_account_switch", "[VK] VK закрыл анонимный вход в звонки — подключаюсь через ваш аккаунт VK", 1, false)
                com.wdtt.client.lite.RawLog.add("[VK] anonymous calls disabled -> account mode")
                withContext(Dispatchers.Main) { TunnelControl.restart(ctx) }
            } else {
                val msg = "VK закрыл анонимный вход в звонки. Войдите в аккаунт VK: Настройки → «Вход в звонок VK»."
                updateLog("vk_anon_closed", msg, 99, true)
                lastFatalError.value = msg
                withContext(Dispatchers.Main) { TunnelControl.stop(ctx, "VK закрыл анонимный вход, входа в аккаунт VK нет") }
            }
        }
    }

    @Volatile private var teamsUnavailableHandled = false

    /**
     * 2.2.15: канал [failed] не дал войти — временно переходим на следующий (VK Teams →
     * аккаунт VK → MAX по кругу) и переподключаемся. false — переходить некуда.
     */
    private suspend fun fallBackChannel(ctx: android.content.Context, failed: String, isSwitching: Boolean, reason: String): Boolean {
        if (!com.wdtt.client.lite.InternetCheck.direct()) {
            com.wdtt.client.lite.RawLog.add("[КАНАЛ] ${com.wdtt.client.lite.ChannelFallback.name(failed)}: интернета нет — канал не меняю")
            abortStart(isSwitching, NO_NETWORK)
            return true
        }
        // 2.2.20: причина — в сохраняемый журнал (16.12 переход с MAX был виден, причина — нет).
        com.wdtt.client.lite.RawLog.add("[КАНАЛ] ${com.wdtt.client.lite.ChannelFallback.name(failed)}: войти не удалось — ${reason.take(160)}")
        val signedIn = withContext(Dispatchers.Main) { com.wdtt.client.vkauth.VkSession.hasSessionCookie() }
        val next = com.wdtt.client.lite.ChannelFallback.onFailed(failed, { com.wdtt.client.lite.ChannelFallback.available(ctx, it, signedIn) })
            ?: return false
        val name = com.wdtt.client.lite.ChannelFallback.name(next)
        updateLog("channel_fallback", "[КАНАЛ] ${com.wdtt.client.lite.ChannelFallback.name(failed)} недоступен ($reason) — подключаюсь через $name", 1, false)
        abortStart(isSwitching, "Переход на $name")
        withContext(Dispatchers.Main) { TunnelControl.restart(ctx) }
        return true
    }

    /**
     * VK Teams не выдал TURN-креды (гость/звонок не создались). Выполнен вход в аккаунт
     * VK — переключаемся на аккаунт и переподключаемся. Входа нет — понятная ошибка
     * вместо бесконечных попыток: VK Teams временно недоступен.
     */
    private fun handleTeamsUnavailable() {
        val ctx = lastContext?.get()?.applicationContext ?: return
        scope.launch {
            // В канале «Прямой» сервер отвечает напрямую — VK Teams лишь запас, канал не меняем.
            val directChannel = currentParams?.vkAuthMode.equals(SettingsStore.VK_AUTH_DIRECT, ignoreCase = true)
            if (directChannel && !routeDirect) delay(5_000) // прямой путь подтверждается через ~3 с после запуска
            if (directChannel && routeDirect) {
                updateLog("vk_teams_fallback", "[КАНАЛ] VK Teams недоступен, но прямой путь работает — остаюсь на нём", 1, false)
                return@launch
            }
            // 2.2.57: отказ из-за пропавшей сети — не отказ VK Teams (журнал 26.12, 08:02:
            // смена канала без сети выключила VPN). Ждём сеть и даём клиенту подключиться.
            if (!com.wdtt.client.lite.InternetCheck.direct()) {
                com.wdtt.client.lite.RawLog.add("[КАНАЛ] Интернета нет — канал не меняю, жду сеть")
                val client = process
                var online = 0
                while (online < 3) {
                    delay(10_000)
                    if (process !== client || currentParams == null || activeWorkers.value > 0) {
                        teamsUnavailableHandled = false
                        return@launch
                    }
                    if (online > 0 || com.wdtt.client.lite.InternetCheck.direct()) online++
                }
            }
            val signedIn = withContext(Dispatchers.Main) { com.wdtt.client.vkauth.VkSession.hasSessionCookie() }
            // 2.2.15: следующий канал по кругу (аккаунт VK → MAX), временно — настройка не меняется.
            val next = com.wdtt.client.lite.ChannelFallback.onFailed(SettingsStore.VK_AUTH_TEAMS, { com.wdtt.client.lite.ChannelFallback.available(ctx, it, signedIn) })
            if (next == SettingsStore.VK_AUTH_ACCOUNT && !signedIn) {
                com.wdtt.client.vkauth.VkAccounts.swap(ctx, "VK Teams недоступен, основного входа нет")
            }
            if (next != null) {
                updateLog("vk_teams_fallback", "[КАНАЛ] VK Teams недоступен — подключаюсь через ${com.wdtt.client.lite.ChannelFallback.name(next)}", 1, false)
                withContext(Dispatchers.Main) { TunnelControl.restart(ctx) }
            } else {
                val msg = "VK Teams сейчас недоступен. Войдите в аккаунт VK или MAX в настройках подключения."
                updateLog("vk_teams_closed", msg, 99, true)
                lastFatalError.value = msg
                withContext(Dispatchers.Main) { TunnelControl.stop(ctx, "VK Teams недоступен, входа в аккаунт VK нет") }
            }
        }
    }

    /**
     * The server gave no RAW config in 50 s. An OBS key: its server has no RAW listener
     * (an original WDTT install), so the profile goes over WireGuard for a day and the
     * tunnel restarts. Other keys (RAW only): reconnect.
     */
    private val NO_RAW_RETRY_MS = 3600_000L

    private fun handleNoRawConfig() {
        val ctx = lastContext?.get()?.applicationContext ?: return
        scope.launch {
            val settings = SettingsStore(ctx)
            val id = settings.currentProfileId.first()
            val profile = if (id.isBlank()) null else ProfilesStore(ctx).getProfileOnce(id)
            if (profile != null && profile.isObs && !profile.isProxy) {
                // 2.2.66: на час, не на сутки. Настройки RAW не приходят и при плохой сети (белые
                // списки, слабый сигнал), а не только у сервера без RAW; на сутки профиль застревал
                // в старом режиме WireGuard с обрывами (HONOR, журналы 29.12).
                com.wdtt.client.lite.LiteSettings(ctx).markNoRaw(id, System.currentTimeMillis() + NO_RAW_RETRY_MS)
                updateLog("no_raw", "[RAW] Сервер не прислал настройки RAW за 50 с — час подключаю этот профиль через WireGuard", 1, false)
                com.wdtt.client.lite.RawLog.add("[RAW] no RAW config: profile ${profile.name} -> WireGuard for 1 h")
                withContext(Dispatchers.Main) { TunnelControl.restart(ctx) }
            } else {
                updateLog("no_raw", "[RAW] Сервер не прислал настройки — переподключаюсь", 1, false)
                reconnectAll("нет настроек RAW", force = true)
            }
        }
    }

    // ── TCP keeps dying on this network → try UDP (bug 6) ──
    // Some networks cut long TCP connections to VK: every stream dies at once every
    // ~20 s, and the client reconnects the same way forever. Three such mass drops
    // in 3 minutes on TCP switch the session to UDP; if UDP brings no streams up in
    // 40 s, TCP comes back and the session stays on it.
    private val massDrops = ArrayDeque<Long>()
    private var lastActiveCount = 0
    @Volatile private var udpTriedThisSession = false
    @Volatile private var udpSwitchAtMs = 0L
    /** На UDP: потоков меньше половины с этого момента (0 — всё хорошо). */
    @Volatile private var udpWeakSinceMs = 0L
    /** До этого момента падения потоков не считаются обрывами TCP. */
    @Volatile var ignoreTransportDropsUntilMs = 0L
    @Volatile private var lastQuotaErrorAtMs = 0L

    /**
     * TCP → UDP, если потоки по TCP массово рвутся, и обратно, если UDP хуже.
     *
     * Журнал 09.12: три наших же сброса «стоит весь туннель» сочлись за обрывы
     * TCP, клиент ушёл на UDP и остался там на 3 часа, хотя потом по UDP VK
     * не выдавал relay (486, 0–2 потока из 18). Теперь:
     *  - падения после сброса туннеля и смены сети не считаются;
     *  - UDP — проба: если на нём меньше половины потоков 60 с или VK
     *    отвечает «квота исчерпана», — обратно на TCP (до конца сеанса).
     */
    private fun noteActiveForTransport(active: Int) {
        val p = currentParams ?: return
        val now = System.currentTimeMillis()
        val prev = lastActiveCount
        lastActiveCount = active
        if (com.wdtt.client.lite.ProxyLinks.isProxyLink(p.connectionPassword)) return
        val transport = SettingsStore.normalizeTurnTransport(p.turnTransport)
        if (udpSwitchAtMs > 0L && transport == SettingsStore.TURN_TRANSPORT_UDP) {
            if (transportRestartInProgress || now - udpSwitchAtMs < 20_000L) return
            val total = p.workersPerHash.coerceAtLeast(1)
            val weak = active * 2 < total
            if (!weak) { udpWeakSinceMs = 0L; return }
            if (udpWeakSinceMs == 0L) udpWeakSinceMs = now
            val quota = now - lastQuotaErrorAtMs < 30_000L
            val zeroTooLong = active == 0 && now - udpSwitchAtMs > 40_000L
            if (zeroTooLong || quota || now - udpWeakSinceMs > 60_000L) {
                val why = when {
                    quota -> "VK отвечает «квота relay исчерпана»"
                    active == 0 -> "ни одного потока"
                    else -> "потоков $active из $total больше минуты"
                }
                udpSwitchAtMs = 0L
                udpWeakSinceMs = 0L
                updateLog("udp_fallback", "[СЕТЬ] UDP работает хуже ($why) — возвращаю TCP", 1, false)
                com.wdtt.client.lite.RawLog.add("[СЕТЬ] UDP работает хуже ($why) — возвращаю TCP до конца сеанса")
                currentParams = p.copy(turnTransport = SettingsStore.TURN_TRANSPORT_TCP)
                reconnectAll("UDP хуже — обратно TCP", force = true, preserveVpn = true)
            }
            return
        }
        if (transport != SettingsStore.TURN_TRANSPORT_TCP || udpTriedThisSession || transportRestartInProgress) return
        if (now < ignoreTransportDropsUntilMs) return
        if (prev >= 4 && active <= prev / 4) {
            massDrops.addLast(now)
            while (massDrops.isNotEmpty() && now - massDrops.first() > 180_000L) massDrops.removeFirst()
            if (massDrops.size >= 3) {
                massDrops.clear()
                udpTriedThisSession = true
                udpSwitchAtMs = now
                udpWeakSinceMs = 0L
                updateLog("udp_switch", "[СЕТЬ] Потоки по TCP массово рвутся в этой сети — пробую UDP", 1, false)
                com.wdtt.client.lite.RawLog.add("[СЕТЬ] TCP рвётся 3 раза за 3 мин — пробую UDP (вернусь на TCP, если UDP хуже)")
                currentParams = p.copy(turnTransport = SettingsStore.TURN_TRANSPORT_UDP)
                reconnectAll("TCP рвётся — пробую UDP", force = true, preserveVpn = true)
            }
        }
    }

    private fun resetTransportFallback() {
        massDrops.clear(); lastActiveCount = 0; udpTriedThisSession = false; udpSwitchAtMs = 0L
        udpWeakSinceMs = 0L; ignoreTransportDropsUntilMs = 0L; lastQuotaErrorAtMs = 0L
    }

    /** The running connection is a VLESS↔WDTT bridge (WireGuard stays inside the Go client). */
    @Volatile var bridgeActive = false

    fun reloadWireGuard() {
        if (running.value && currentParams?.isSocksMode != true) {
            scope.launch {
                wgHelper?.reloadTunnel()
            }
        }
    }

    /** 2.2.58: изменения в «Обходе» действуют сразу. Пауза — чтобы несколько отметок подряд применились разом. */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun startBypassWatch(context: android.content.Context): Job = scope.launch {
        val s = SettingsStore(context)
        kotlinx.coroutines.flow.combine(
            listOf(s.bypassRoutes, s.excludedApps, s.allowedApps, s.isWhitelist, s.ruDirect)
        ) { it.joinToString("\u0000") }
            .distinctUntilChanged()
            .drop(1)
            .debounce(1_500)
            .collect { applyBypass() }
    }

    /** Новые маршруты и приложения без разрыва соединения; не вышло — переподключение. */
    suspend fun applyBypass() {
        while (running.value && pausedForNetwork) delay(1_000)
        val p = currentParams ?: return
        if (!running.value) return
        if (!isRawTunModeActive()) {
            reloadWireGuard()
            return
        }
        val live = !com.wdtt.client.lite.ProxyLinks.isProxyLink(p.connectionPassword) &&
            RawTunEngine.swapTun { writeGoCommand("TUN_SWAP") }
        if (live) {
            addNetworkLog("[ОБХОД] Изменения применены без переподключения")
        } else {
            addNetworkLog("[ОБХОД] Изменения применяются переподключением")
            reconnectAll("изменён список обхода", force = true)
        }
    }

    // ==================== CAPTCHA SOLVER (WebView Mode) ====================

    /**
     * Вызывается при получении CAPTCHA_SOLVE от Go-процесса.
     * auto: одна короткая скрытая попытка для Go-оркестратора.
     * manual: сразу видимый WebView.
     * selected: старое поведение из UI, когда пользователь сам выбрал режим.
     * Результат ВСЕГДА отправляется обратно в Go через writeCaptchaResult.
     */
    private suspend fun handleCaptchaSolve(requestMode: String, redirectUri: String, sessionToken: String) {
        val ctx = lastContext?.get() ?: run {
            writeCaptchaResult("error:context is null")
            return
        }
        val mode = requestMode.lowercase()

        try {
            if (mode == "manual") {
                VkWebViewCookies.clearCaptchaCookies()
            }
            val token = when (mode) {
                "auto" -> solveSingleAutoWebViewCaptcha(redirectUri, sessionToken)
                "manual" -> {
                    updateLog("captcha_wv_step_1", "[КАПЧА WBV] Создание ручного WebView...", 5, false)
                    ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
                else -> {
                    if (currentCaptchaSolveMethod == "auto") {
                        solveAutoWebViewCaptcha(ctx, redirectUri, sessionToken)
                    } else {
                        updateLog("captcha_wv_step_1", "[КАПЧА WBV] Создание ручного WebView...", 5, false)
                        ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                    }
                }
            }
            updateLog("captcha_wv_step_4", "[КАПЧА WBV] Капча решена ✓", 5, false)
            writeCaptchaResult(token)
        } catch (e: IllegalStateException) {
            val errorMsg = e.message ?: "WV state error"
            updateLog("captcha_wv_err", "[КАПЧА WBV] $errorMsg", 5, true)
            writeCaptchaResult("error:$errorMsg")
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            updateLog("captcha_wv_err", "[КАПЧА WBV] Таймаут WebView", 5, true)
            writeCaptchaResult("error:timeout")
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            updateLog("captcha_wv_err", "[КАПЧА WBV] Отменено", 5, true)
            writeCaptchaResult("error:cancelled")
        } catch (e: Exception) {
            val errorMsg = e.message ?: "${e::class.simpleName}"
            if (errorMsg != "tunnel stopped") {
                updateLog("captcha_wv_err", "[КАПЧА WBV] Ошибка — $errorMsg", 5, true)
            }
            writeCaptchaResult("error:$errorMsg")
        }

        // WebView уничтожен в finally блоке соответствующего менеджера.
        updateLog("captcha_wv_step_6", "[КАПЧА WBV] WebView уничтожен", 5, false)
    }

    private suspend fun solveSingleAutoWebViewCaptcha(
        redirectUri: String,
        sessionToken: String
    ): String {
        updateLog("captcha_wv_step_1", "[КАПЧА WBV] Авто WebView попытка 10с...", 5, false)
        return CaptchaWebViewManager.solveCaptchaAsync(redirectUri, sessionToken) { step ->
            updateLog("captcha_wv_auto_step", "[КАПЧА WBV] $step", 5, false)
        }
    }

    private suspend fun solveAutoWebViewCaptcha(
        ctx: Context,
        redirectUri: String,
        sessionToken: String
    ): String {
        for (attempt in 1..2) {
            updateLog("captcha_wv_step_1", "[КАПЧА WBV] Авто WebView попытка $attempt/2...", 5, false)
            try {
                return CaptchaWebViewManager.solveCaptchaAsync(redirectUri, sessionToken) { step ->
                    updateLog("captcha_wv_auto_step", "[КАПЧА WBV] $step", 5, false)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                updateLog("captcha_wv_timeout_$attempt", "[КАПЧА WBV] Авто таймаут 10с ($attempt/2)", 5, attempt == 2)
                if (attempt == 2) {
                    updateLog("captcha_wv_fallback", "[КАПЧА WBV] 2 таймаута авто, открыт ручной WebView", 5, false)
                    return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
            } catch (e: IllegalStateException) {
                if (e.message == CaptchaWebViewManager.ERROR_SLIDER_DETECTED) {
                    updateLog("captcha_wv_fallback", "[КАПЧА WBV] Обнаружен слайдер, открыт ручной WebView", 5, false)
                    return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
                throw e
            }
        }
        return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
    }

    /**
     * Записывает результат решения капчи в stdin Go-процесса.
     */
    private fun writeCaptchaResult(result: String) {
        if (!writeGoCommand("CAPTCHA_RESULT|$result")) {
            updateLog("captcha_write_err", "[КАПЧА] Ошибка записи в процесс", 200, true)
        }
    }

    /** Одна строка-команда в stdin Go-процесса. false — процесса нет или запись не удалась. */
    /** Сеть меняется: Go откладывает новые креды после массового обрыва (перезапуск может их отменить). */
    fun noteNetworkChanging() { writeGoCommand("NET_CHANGE") }

    /** 2.2.18: тип сети, по которой идёт туннель, — серверу для статистики мобильного трафика. */
    fun reportNetType(context: android.content.Context) {
        val t = com.wdtt.client.NetTypeProbe.current(context)
        if (t.isNotEmpty()) writeGoCommand("NET_TYPE $t")
        reportNetInfo(context)
    }

    /** 3.0.1: оператор и белые списки — в карточку устройства у админа (go_client/net_report.go). */
    fun reportNetInfo(context: android.content.Context, whitelist: Boolean? = null) {
        val cell = com.wdtt.client.NetTypeProbe.current(context) == com.wdtt.client.NetTypeProbe.CELL
        val op = if (cell) com.wdtt.client.lite.SimOperator.displayName(context) else ""
        val wl = if (whitelist != null) (if (whitelist) "yes" else "no") else when (com.wdtt.client.WhitelistProbe.status.value) {
            com.wdtt.client.WhitelistProbe.Status.WHITELIST -> "yes"
            com.wdtt.client.WhitelistProbe.Status.OPEN -> "no"
            else -> ""
        }
        val q = listOfNotNull(
            op.takeIf { it.isNotEmpty() }?.let { "op=" + java.net.URLEncoder.encode(it.take(40), "UTF-8") },
            wl.takeIf { it.isNotEmpty() }?.let { "wl=$it" },
        ).joinToString("&")
        writeGoCommand("NET_INFO $q")
    }

    /** 2.2.21: сменилась сота или вид мобильной сети — Go сразу проверяет потоки. */
    fun noteCellChange(what: String) {
        if (writeGoCommand("CELL_CHANGE")) android.util.Log.d("WDTT", "cell change: $what")
    }

    /** Белые списки включили/сняли: Go выключает/включает прямой путь до сервера. */
    fun noteWhitelist(on: Boolean) {
        writeGoCommand(if (on) "WHITELIST_ON" else "WHITELIST_OFF")
        lastContext?.get()?.let { reportNetInfo(it, on) }
    }

    private fun writeGoCommand(command: String): Boolean {
        val proc = process
        if (proc == null || !proc.isAlive) return false
        return synchronized(goStdinLock) {
            runCatching {
                proc.outputStream.write("$command\n".toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()
            }.isSuccess
        }
    }

    /**
     * Экран выключился/включился. При выключенном экране Go шлёт keepalive
     * реже, чтобы радио спало; при включении сразу проверяет все потоки.
     */
    fun setScreenOn(on: Boolean) {
        if (screenOn == on) return
        screenOn = on
        if (on) {
            writeGoCommand("SCREEN_ON")
            idleJob?.cancel(); idleJob = null
            restoreIdleWorkers("экран включён")
        } else {
            // «Удержание» (2.2.1): обычные keepalive и все потоки и при выключенном экране.
            if (com.wdtt.client.lite.SleepMode.lowPowerKeepalive(sleepMode)) writeGoCommand("SCREEN_OFF")
            if (com.wdtt.client.lite.SleepMode.idleAfterMs(sleepMode) != null) startIdleWatch()
        }
    }

    /** Режим при выключенном экране; ставит TunnelService из настроек. */
    @Volatile var sleepMode: String = com.wdtt.client.lite.SleepMode.BALANCED
        private set

    fun applySleepMode(mode: String) {
        val m = com.wdtt.client.lite.SleepMode.normalize(mode)
        if (m == sleepMode) return
        sleepMode = m
        if (!screenOn && running.value) {
            addNetworkLog("[СОН] Режим при выключенном экране: ${com.wdtt.client.lite.SleepMode.title(m)}")
            if (com.wdtt.client.lite.SleepMode.lowPowerKeepalive(m)) writeGoCommand("SCREEN_OFF") else writeGoCommand("SCREEN_ON")
            if (com.wdtt.client.lite.SleepMode.idleAfterMs(m) == null) {
                idleJob?.cancel(); idleJob = null
                restoreIdleWorkers("режим «удержание»")
            } else if (idleJob?.isActive != true) startIdleWatch()
        }
    }

    // ─── Меньше потоков в простое (2.1.5, с 2.1.7 без перезапуска) ───
    // Экран выключен 5 мин и 2 мин почти нет трафика → клиент по команде IDLE_ON
    // усыпляет все группы, кроме первой (остаются 9 потоков). Экран включился или
    // пошла загрузка → IDLE_OFF, группы просыпаются. Клиент при этом не
    // перезапускается: первая группа работает всё время, VPN не прерывается и в
    // шторке нет «Переподключение» (в 2.1.5–2.1.6 было при каждом включении экрана).
    private const val IDLE_WORKERS = 9
    private const val IDLE_QUIET_MS = 2 * 60_000L
    private const val IDLE_QUIET_BPS = 20_000L   // ниже — простой (18 потоков в покое дают ~3 КБ/с)
    private const val IDLE_LOAD_BPS = 50_000L    // выше — нагрузка, будим потоки
    @Volatile private var idleJob: Job? = null
    @Volatile private var idleParked = false     // клиенту отправлен IDLE_ON
    @Volatile private var idleLastSwitchMs = 0L

    private fun uidBytes(): Long {
        val uid = android.os.Process.myUid()
        return android.net.TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L) +
            android.net.TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
    }

    /** 2.2.33: «Авто» — по скорости трафика оставляет 1, 2 или все группы потоков, без переподключения. */
    fun startAutoWatch(context: android.content.Context): Job = scope.launch {
        val lite = com.wdtt.client.lite.LiteSettings(context)
        val auto = lite.powerAuto
        var shown: com.wdtt.client.lite.PowerLevel? = null
        var load: com.wdtt.client.lite.AutoPower.Load? = null
        var lastBytes = uidBytes()
        var lastAt = android.os.SystemClock.elapsedRealtime()
        while (isActive) {
            delay(5_000)
            val now = android.os.SystemClock.elapsedRealtime()
            val bytes = uidBytes()
            val bps = (bytes - lastBytes).coerceAtLeast(0L) * 1000L / (now - lastAt).coerceAtLeast(1L)
            lastBytes = bytes; lastAt = now
            val p = currentParams
            if (p == null || !running.value || pausedForNetwork || transportRestartInProgress ||
                com.wdtt.client.lite.ProxyLinks.isProxyLink(p.connectionPassword) || !auto.first()
            ) {
                load = null
                shown = null
                continue
            }
            val current = load ?: com.wdtt.client.lite.AutoPower.Load(now).also { load = it }
            val level = current.level(now, bps, com.wdtt.client.lite.AutoPower.saving(context))
            val groups = if (level == com.wdtt.client.lite.PowerLevel.Maximum) 0 else level.workers / IDLE_WORKERS
            writeGoCommand("GROUPS $groups") // повтор клиент пропускает
            // Главный экран и виджет показывают уровень, который сейчас действует.
            if (level != shown) {
                lite.savePowerLevel(level)
                shown = level
            }
        }
    }

    private fun startIdleWatch() {
        idleJob?.cancel()
        idleJob = scope.launch {
            val offAt = android.os.SystemClock.elapsedRealtime()
            var lastBytes = uidBytes()
            var lastAt = offAt
            var quietSince = offAt
            while (isActive && !screenOn) {
                delay(30_000)
                val now = android.os.SystemClock.elapsedRealtime()
                val bytes = uidBytes()
                val bps = (bytes - lastBytes).coerceAtLeast(0L) * 1000L / (now - lastAt).coerceAtLeast(1L)
                lastBytes = bytes; lastAt = now
                if (bps > IDLE_QUIET_BPS) quietSince = now
                val p = currentParams ?: continue
                if (!running.value || pausedForNetwork || transportRestartInProgress) continue
                if (com.wdtt.client.lite.ProxyLinks.isProxyLink(p.connectionPassword)) continue
                // В «Авто» потоками управляет startAutoWatch.
                if (lastContext?.get()?.let { com.wdtt.client.lite.LiteSettings(it).powerAuto.first() } == true) continue
                val idleAfter = com.wdtt.client.lite.SleepMode.idleAfterMs(sleepMode) ?: continue
                if (!idleParked) {
                    if (p.workersPerHash > IDLE_WORKERS &&
                        now - offAt >= idleAfter &&
                        now - quietSince >= IDLE_QUIET_MS &&
                        now - idleLastSwitchMs >= 60_000L &&
                        writeGoCommand("IDLE_ON")
                    ) {
                        idleParked = true
                        idleLastSwitchMs = now
                        addNetworkLog(
                            "[ЭКОНОМИЯ] Экран выключен ${(now - offAt) / 60_000} мин, трафика почти нет — " +
                                "оставляю $IDLE_WORKERS потоков из ${p.workersPerHash}, без перезапуска"
                        )
                    }
                } else if (bps > IDLE_LOAD_BPS && now - idleLastSwitchMs >= 30_000L) {
                    restoreIdleWorkers("пошла загрузка (${bps / 1000} КБ/с)")
                }
            }
        }
    }

    private fun restoreIdleWorkers(reason: String) {
        if (!idleParked) return
        idleParked = false
        idleLastSwitchMs = android.os.SystemClock.elapsedRealtime()
        if (writeGoCommand("IDLE_OFF")) {
            addNetworkLog("[ЭКОНОМИЯ] $reason — бужу остальные потоки, без перезапуска")
        }
    }

    /**
     * Резервный аккаунт VK (2.1.8): основной не пускает (заморожен, сессия
     * слетела) — меняем аккаунты местами и перезапускаем туннель. true — переключились.
     */
    private suspend fun switchToBackupVkAccount(ctx: android.content.Context, message: String?): Boolean {
        val lostSession = !withContext(Dispatchers.Main) { com.wdtt.client.vkauth.VkSession.hasSessionCookie() }
        if (!lostSession && !com.wdtt.client.vkauth.VkAccounts.looksLikeAccountProblem(message)) return false
        if (!com.wdtt.client.vkauth.VkAccounts.autoSwitch(ctx, "основной не пускает (${message?.take(80)})")) return false
        VkAuthWebViewManager.forgetCachedCreds()
        updateLog("vk_backup_switch", "[VK] Основной аккаунт VK не пускает — переключаюсь на резервный", 1, false)
        withContext(Dispatchers.Main) { TunnelControl.restart(ctx) }
        return true
    }

    private suspend fun handleVkAuthRequired(hash: String) {
        val ctx = lastContext?.get()
        if (ctx == null) {
            writeTurnCredsError()
            return
        }
        if (hash == com.wdtt.client.max.PersonalMax.TURN_KEY) {
            updateLog("max_auth_refresh", "[MAX] Обновление TURN MAX…", 5, false)
            runCatching { com.wdtt.client.max.PersonalMax(ctx.applicationContext).credentials() }
                .onSuccess { writeTurnCreds(hash, it); updateLog("max_auth_refresh_ok", "[MAX] TURN MAX обновлён", 5, false) }
                .onFailure { writeTurnCredsError(); updateLog("max_auth_refresh_fail", "[MAX] Ошибка: ${it.message}", 99, true) }
            return
        }
        updateLog("vk_auth_refresh", "[VK Auth] Обновление TURN для ${hash.take(8)}…", 5, false)
        try {
            val result = VkAuthWebViewManager.authenticate(ctx, hash)
            val creds = result.getOrElse {
                writeTurnCredsError()
                val lostSession = !withContext(Dispatchers.Main) { com.wdtt.client.vkauth.VkSession.hasSessionCookie() }
                if (lostSession || com.wdtt.client.vkauth.VkAccounts.looksLikeAccountProblem(it.message)) {
                    com.wdtt.client.vkauth.VkAccountHealth.broken(it.message ?: "нет сессии VK")
                }
                if (switchToBackupVkAccount(ctx.applicationContext, it.message)) return
                updateLog("vk_auth_refresh_fail", "[VK Auth] Ошибка: ${it.message}", 99, true)
                return
            }
            writeTurnCreds(hash, creds)
            com.wdtt.client.vkauth.VkAccountHealth.ok()
            updateLog("vk_auth_refresh_ok", "[VK Auth] TURN обновлены", 5, false)
        } catch (e: Exception) {
            writeTurnCredsError()
            updateLog("vk_auth_refresh_fail", "VK auth: ${e.message}", 99, true)
        }
    }

    private fun writeTurnCreds(hash: String, creds: VkTurnCreds) {
        val proc = process
        if (proc == null || !proc.isAlive) return
        try {
            val line = VkAuthWebViewManager.encodeTurnCredsPayload(hash, creds)
            proc.outputStream.write(line.toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        } catch (e: Exception) {
            updateLog("vk_auth_write_err", "Ошибка записи TURN: ${e.message}", 200, true)
        }
    }

    private fun writeTurnCredsError() {
        val proc = process
        if (proc == null || !proc.isAlive) return
        try {
            proc.outputStream.write("TURN_CREDS|error:cancelled\n".toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        } catch (_: Exception) {
        }
    }

    fun clearLogs() {
        logs.value = emptyList()
        activeWorkers.value = 0
    }

    fun startCooldown(seconds: Int) {
        cooldownJob?.cancel()
        cooldownSeconds.value = seconds
        cooldownJob = scope.launch(Dispatchers.Main) {
            while (cooldownSeconds.value > 0) {
                delay(1000)
                cooldownSeconds.update { it - 1 }
            }
        }
    }

    private fun Throwable.readableMessage(): String {
        val text = message ?: localizedMessage
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }

    private fun resetConnectionPipeline() {
        pipelineHideJob?.cancel()
        pipelineHideJob = null
        cancelPipelineStepTimeout()
        if (!isConnectionPipelineEnabled) {
            connectionPipeline.value = ConnectionPipelineState()
            return
        }
        connectionPipeline.value = ConnectionPipelineState(
            current = ConnectionStep.DNS,
            completed = emptySet(),
            visible = true,
            transportKind = when {
                currentParams?.isRawTunMode == true -> ConnectionTransportKind.RAW
                currentParams?.isSocksMode == true -> ConnectionTransportKind.SOCKS
                else -> ConnectionTransportKind.VPN
            },
            // Raw и Direct(noDtls) идут напрямую RTP-obfs AEAD, без DTLS —
            // шаг DTLS в схеме имеет смысл показывать только для
            // классического VPN-режима.
            dtlsUsed = currentParams?.let { !it.noDtls && !it.isRawTunMode } ?: true,
        )
        armPipelineStepTimeout(ConnectionStep.DNS)
    }

    private fun transportPipelineStep(): ConnectionStep = when {
        currentParams?.isRawTunMode == true -> ConnectionStep.RAW
        currentParams?.isSocksMode == true -> ConnectionStep.SOCKS
        else -> ConnectionStep.VPN
    }

    fun isSocksModeActive(): Boolean = currentParams?.isSocksMode == true

    fun activeSocksListenAddress(): String? =
        currentParams?.takeIf { it.isSocksMode && !it.isRawTunMode }?.socksListenAddress

    /**
     * Сводка текущего режима/настроек подключения без секретов (пароли, VK-
     * хеши, adminPassword и т.п. намеренно не включены) — для кнопки
     * "Поделиться" на экране логов. peer — это адрес сервера, не секрет.
     */
    fun connectionDiagnosticsSummary(): String {
        val p = currentParams ?: return "Нет активного/последнего подключения"
        val mode = when {
            p.isRawTunMode -> "Raw"
            p.isSocksMode -> "SOCKS5"
            else -> "VPN (WireGuard)"
        }
        return buildString {
            appendLine("Режим: $mode")
            appendLine("Сервер (peer): ${p.peer}")
            appendLine("Протокол: ${p.protocol}")
            appendLine("Воркеров на хеш: ${p.workersPerHash}")
            appendLine("Маскировка: ${p.obfsMode}")
            appendLine("VK auth: ${p.vkAuthMode} (${p.vkAnonPath})")
            appendLine("Captcha: ${p.captchaMode}/${p.captchaSolveMethod}")
            appendLine("DNS: ${p.goDnsArg}")
            appendLine("Без DTLS: ${p.noDtls}")
            appendLine("TURN-транспорт: ${p.turnTransport}")
            appendLine("Свои TURN-адреса: ${p.turnHosts.ifBlank { "нет" }}")
            append("Подробные логи: ${p.detailedLogs}")
        }
    }

    private fun hideConnectionPipeline() {
        pipelineHideJob?.cancel()
        pipelineHideJob = null
        cancelPipelineStepTimeout()
        connectionPipeline.value = ConnectionPipelineState()
    }

    private fun scheduleHideConnectionPipeline() {
        pipelineHideJob?.cancel()
        pipelineHideJob = scope.launch {
            delay(PIPELINE_HIDE_AFTER_SUCCESS_MS)
            val state = connectionPipeline.value
            if (state.visible && state.failed == null && state.current == ConnectionStep.DONE) {
                connectionPipeline.value = ConnectionPipelineState()
            }
        }
    }

    private fun cancelPipelineStepTimeout() {
        pipelineStepTimeoutJob?.cancel()
        pipelineStepTimeoutJob = null
    }

    private fun isAccountVkAuthActive(): Boolean =
        currentParams?.vkAuthMode?.equals("anonymous", ignoreCase = true) == false

    private fun pipelineTimeoutFor(step: ConnectionStep): Long = when (step) {
        ConnectionStep.VK -> PIPELINE_VK_STEP_TIMEOUT_MS
        ConnectionStep.RAW -> PIPELINE_RAW_STEP_TIMEOUT_MS
        ConnectionStep.DTLS -> PIPELINE_DTLS_STEP_TIMEOUT_MS
        else -> PIPELINE_STEP_TIMEOUT_MS
    }

    private fun armPipelineStepTimeout(step: ConnectionStep?) {
        cancelPipelineStepTimeout()
        // Туннель уже работал: новые потоки (пробуждение запасных) — не подключение (журнал 25.12, 02:00).
        if (sessionConnected) return
        if (step == null || step == ConnectionStep.DONE) return
        // 2.2.57: у проверки DNS свои пределы и запасной путь; таймер обрывал её раньше ответа
        // и выключал VPN (журнал 26.12, 21:42).
        if (step == ConnectionStep.DNS) return
        // Много потоков поднимаются постепенно; капча / вход по аккаунту VK ждут пользователя.
        if (step == ConnectionStep.WORKERS || step == ConnectionStep.CAPTCHA) return
        if (step == ConnectionStep.VK && isAccountVkAuthActive()) return

        val timeoutMs = pipelineTimeoutFor(step)
        pipelineStepTimeoutJob = scope.launch {
            delay(timeoutMs)
            val state = connectionPipeline.value
            if (!state.visible || state.failed != null || state.current != step) return@launch
            when (stepTimeoutAction(sessionConnected, process?.isAlive == true)) {
                StepTimeoutAction.IGNORE -> Unit
                StepTimeoutAction.KEEP_TRYING -> updateLog(
                    "pipeline_timeout",
                    "[СХЕМА] Шаг «${step.label}» не завершился за ${timeoutMs / 1000} с — попытки продолжаются",
                    99,
                    true,
                )
                StepTimeoutAction.STOP -> onPipelineStepTimeout(step, timeoutMs)
            }
        }
    }

    private fun onPipelineStepTimeout(step: ConnectionStep, timeoutMs: Long = pipelineTimeoutFor(step)) {
        cancelPipelineStepTimeout()
        pipelineHideJob?.cancel()
        pipelineHideJob = null
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else {
                state.copy(failed = step, timedOut = true, current = step, timeoutSec = (timeoutMs / 1000L).toInt())
            }
        }
        updateLog(
            "pipeline_timeout",
            "[СХЕМА] Шаг «${step.label}» не завершился за ${timeoutMs / 1000} с — подключение остановлено",
            99,
            true
        )
        startJob?.cancel()
        startJob = null
        if (running.value || process != null) {
            stopRawTunIfNeeded()
            scope.launch(Dispatchers.Main) {
                wgHelper?.stopTunnel()
            }
            killProcess("шаг «${step.label}» не завершился за ${timeoutMs / 1000} с")
            markRunning(false)
            isConnecting.value = false
            activeWorkers.value = 0
            currentParams = null
            runCatching { ManlCaptchaWebViewManager.cancelCaptcha() }
        } else {
            finishConnectingFailed()
        }
    }

    /** 2.2.59: VPN уже работает по прямому пути, а вход в звонок ещё идёт — этапы VK не показываем. */
    private fun pipelineDone(): Boolean =
        connectionPipeline.value.let { it.current == ConnectionStep.DONE && it.failed == null }

    private fun setConnectionPipelineCurrent(step: ConnectionStep) {
        if (pipelineDone()) return
        connectionPipeline.update { state ->
            if (!state.visible) state else state.copy(current = step, failed = null, timedOut = false)
        }
        armPipelineStepTimeout(step)
    }

    private fun markConnectionPipelineCompleted(step: ConnectionStep) {
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else {
                state.copy(completed = state.completed + step, failed = null, timedOut = false)
            }
        }
    }

    private fun markConnectionPipelineCaptchaRequired() {
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else {
                state.copy(
                    captchaRequired = true,
                    current = ConnectionStep.CAPTCHA,
                    failed = null,
                    timedOut = false,
                )
            }
        }
        armPipelineStepTimeout(ConnectionStep.CAPTCHA)
    }

    private fun advanceConnectionPipeline(completed: ConnectionStep, next: ConnectionStep) {
        if (pipelineDone()) return
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else {
                state.copy(
                    completed = state.completed + completed,
                    current = next,
                    failed = null,
                    timedOut = false,
                )
            }
        }
        armPipelineStepTimeout(next)
    }

    private fun failConnectionPipeline(step: ConnectionStep) {
        if (step in ConnectionStep.VK..ConnectionStep.DTLS && pipelineDone()) return
        pipelineHideJob?.cancel()
        pipelineHideJob = null
        cancelPipelineStepTimeout()
        connectionPipeline.update { state ->
            if (!state.visible) state else state.copy(failed = step, timedOut = false)
        }
    }

    private fun finishConnectionPipeline() {
        var shouldScheduleHide = false
        connectionPipeline.update { state ->
            if (!state.visible) {
                state
            } else if (state.current == ConnectionStep.DONE && state.failed == null) {
                state
            } else {
                shouldScheduleHide = true
                val doneSteps = state.stepsToShow().toSet() + ConnectionStep.DONE
                state.copy(
                    current = ConnectionStep.DONE,
                    completed = doneSteps,
                    failed = null,
                    timedOut = false,
                )
            }
        }
        cancelPipelineStepTimeout()
        if (shouldScheduleHide) {
            scheduleHideConnectionPipeline()
        }
    }

    private fun wrapHandshakeWaitMessage(count: Int): String =
        "[WRAP] Handshake не подтвердился ($count). " +
            "Возможно: неверный пароль, сервер недоступен, UDP режет оператор или wdtt-server не запущен"

    private fun shortenWorkerError(line: String): String {
        val attempt = Regex("попытка\\s+(\\d+)", RegexOption.IGNORE_CASE)
            .find(line)?.groupValues?.getOrNull(1)
        val worker = Regex("#(\\d+)").find(line)?.groupValues?.getOrNull(1)
        val prefix = buildString {
            append("[ВОРКЕР")
            if (worker != null) append(" #$worker")
            append("] ")
        }
        val lower = line.lowercase()
        val core = when {
            lower.contains("wrap_auth_timeout") || lower.contains("dtls timeout") ->
                "WRAP/DTLS не подтверждён"
            lower.contains("context canceled") ->
                "DTLS handshake прерван"
            lower.contains("connection refused") ->
                "сервер отклонил подключение"
            lower.contains("connection reset") ->
                "сервер сбросил соединение"
            lower.contains("timeout") || lower.contains("deadline") ->
                "таймаут DTLS handshake"
            lower.contains("turn квота") || lower.contains("quota") ->
                "исчерпана квота TURN"
            lower.contains("turn allocate") ->
                "ошибка TURN Allocate"
            lower.contains("[turn]") ->
                line.substringAfter("[TURN]", line).trim().take(96)
            else ->
                line.substringAfter(": ", line).take(96)
        }
        return buildString {
            append(prefix)
            append(core)
            if (attempt != null) append(" (попытка $attempt)")
        }
    }

    private fun isBenignSocksIpv6Noise(line: String): Boolean {
        val lower = line.lowercase()
        if (!lower.contains("socks")) return false
        if (lower.contains("blocked by rules")) return true
        if (lower.contains("ipv6 skipped") || lower.contains("ipv6")) return true
        // Connect to [2001:…] / :: … no route
        val looksIpv6 = line.contains("::") || (line.contains('[') && line.contains(']') && line.contains(':'))
        return looksIpv6 && (
            lower.contains("no route") ||
                lower.contains("failed to handle") ||
                lower.contains("connect to")
            )
    }

    private fun connectionErrorHint(line: String): String? {
        val lower = line.lowercase()
        if (isBenignSocksIpv6Noise(line)) return null
        return when {
            lower.contains("wrap_auth_timeout") || lower.contains("dtls timeout") ->
                "Сервер не ответил на WRAP/DTLS — проверьте пароль профиля, IP/порт VPS и что wdtt-server запущен"
            lower.contains("context canceled") ->
                "Соединение прервано до handshake — часто сервер недоступен, UDP режет оператор или сменилась сеть"
            lower.contains("connection refused") ->
                "Сервер отклонил подключение — проверьте IP, порт DTLS и что wdtt-server запущен на VPS"
            lower.contains("connection reset") ->
                "Сервер сбросил соединение — возможен неверный пароль WRAP или перезапуск wdtt-server"
            lower.contains("no route") || lower.contains("network is unreachable") ->
                "Нет маршрута до сервера — проверьте интернет; отключите другие VPN/прокси"
            lower.contains("lookup") || lower.contains("no such host") ->
                "DNS не резолвит адрес — смените DNS в ⚙️ → Сеть"
            lower.contains("turn квота") || lower.contains("quota") || lower.contains("486") ->
                "VK исчерпал TURN-слоты — уменьшите число потоков или смените VK-хеш"
            lower.contains("turn allocate") ->
                "Ошибка TURN relay — VK может резать UDP; попробуйте другой хеш или режим капчи"
            lower.contains("rate limit") || lower.contains("flood") || lower.contains("error 29") ->
                "VK временно ограничил запросы — подождите или смените IP/хеш"
            lower.contains("rtp aead") || lower.contains("auth failed") ->
                "Ошибка WRAP/RTP — неверный пароль или несовместимая версия сервера"
            lower.contains("timeout") || lower.contains("deadline") ->
                "Таймаут — сервер не отвечает, проверьте доступность VPS и пароль"
            else -> null
        }
    }
}

data class TunnelParams(
    val peer: String,
    val vkHashes: String,
    val secondaryVkHash: String = "",
    val workersPerHash: Int,
    val port: Int,
    val sni: String = "",
    val connectionPassword: String = "",
    val protocol: String = "udp",
    val captchaMode: String = "auto", // "auto", "wv" или "rjs"
    val captchaSolveMethod: String = "auto", // "manual" или "auto"
    val vkAuthMode: String = SettingsStore.VK_AUTH_TEAMS, // "teams", "account" или "anonymous"
    val vkAnonPath: String = "vkcalls", // "vkcalls" или "legacy" (только anonymous)
    val goDnsArg: String = "yandex", // yandex/cloudflare/google, doh-*, custom:IP, doh:URL
    val obfsMode: String = "unified", // "unified", "audio" or "video"
    val connectionMode: String = SettingsStore.CONNECTION_MODE_VPN, // vpn | socks | box
    val socksPort: Int = SettingsStore.DEFAULT_SOCKS_PORT,
    val socksAuthEnabled: Boolean = false,
    val socksUsername: String = "",
    val socksPassword: String = "",
    /** Экспериментально: RTP-obfs AEAD без DTLS. Нужен сервер с -listen-direct, peer уже должен указывать на direct-порт. */
    val noDtls: Boolean = false,
    /** Транспорт до TURN-relay VK: udp / tcp (TCP — обход UDP-душения, напр. Ростелеком). */
    val turnTransport: String = SettingsStore.TURN_TRANSPORT_UDP,
    /** Свои TURN-адреса вместо адресов VK (IP или IP:порт через запятую), пусто — адреса VK. */
    val turnHosts: String = "",
    val detailedLogs: Boolean = false,
    /** Ключ диагностики сервера (dk= из ссылки), пусто — нет. */
    val diagKey: String = "",
    /** Порты сервера для проверки: "dtls=56000,direct=56002,raw=56003". */
    val diagPorts: String = ""
) {
    /** Go поднимает локальный SOCKS5 (userspace WG) вместо Android GoBackend — верно и для socks, и для rawtun. */
    val isSocksMode: Boolean
        get() = SettingsStore.normalizeConnectionMode(connectionMode) != SettingsStore.CONNECTION_MODE_VPN

    /** rawtun: сырые IP-пакеты напрямую в go_client через TUN-fd, без WireGuard вообще (ни Android, ни userspace). */
    val isRawTunMode: Boolean
        get() = SettingsStore.normalizeConnectionMode(connectionMode) == SettingsStore.CONNECTION_MODE_RAWTUN

    val socksListenAddress: String
        get() = SettingsStore.socksListenAddress(socksPort)
}
