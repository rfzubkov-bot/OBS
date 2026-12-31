package com.wdtt.client

import com.wdtt.client.tunnel.underlyingFingerprint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LinkProperties
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

private const val TUNNEL_NOTIFICATION_CHANNEL_ID = NotificationHelper.TUNNEL_CHANNEL_ID
private const val TUNNEL_NOTIFICATION_ID = 1

class TunnelService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var updateJob: Job? = null
    private var lastNotificationText: String? = null
    private var lastShownText: String? = null
    private var widgetTick = false
    
    // Network Monitoring
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRecoveryJob: Job? = null
    private var lastNetworkRecoveryAttemptMs = 0L
    private var screenStateReceiver: BroadcastReceiver? = null
    private var wakeRecoveryJob: Job? = null
    /** «Экономия батареи»: lets the phone sleep while the screen is off and the tunnel idles. */
    private var batterySaverJob: Job? = null
    @Volatile private var locksReleasedForSaving = false
    private var wakeGraceUntilMs = 0L
    private var screenOffAtMs = 0L
    private var deviceWasInteractive = true
    // Changed from ConnectivityManager callbacks, read from coroutines on other
    // threads: plain collections threw ConcurrentModificationException (crash).
    private val activeNetworks: MutableSet<Network> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val networkFingerprints = java.util.concurrent.ConcurrentHashMap<Network, String>()
    private var lastUnderlyingFingerprint = ""
    private var isTunnelPaused = false
    /** Сеть пропала, но клиента ещё не останавливали: ждём [NO_NETWORK_PAUSE_MS]. */
    private var noNetworkPauseJob: Job? = null
    private var networkLostAtMs = 0L
    private val WEAK_NETWORK_KBPS = 300
    private var recoveringFromNetworkLoss = false
    private var lastVpnReconnectAttemptMs = 0L
    private var wasOnWifi = false

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureTunnelChannel(this)
        createNotificationChannel()
        // Сразу берем лок при создании
        acquireWakeLock()
        setupNetworkCallback()
        // 2.2.69: сторож CPU пересоздаёт подписки на сеть (NetCallbackStats).
        com.wdtt.client.lite.NetCallbackStats.resubscribe = { android.os.Handler(mainLooper).post { resubscribeNetwork() } }
        setupScreenStateReceiver()
        cellWatcher.start()
        RestartTimer.start(applicationContext)
        TunnelManager.scope.launch {
            com.wdtt.client.lite.LiteSettings(applicationContext).sleepMode
                .distinctUntilChanged()
                .collect { TunnelManager.applySleepMode(it) }
        }
        TunnelManager.scope.launch {
            com.wdtt.client.lite.LiteSettings(applicationContext).connectionNotification
                .distinctUntilChanged()
                .collect { on ->
                    if (on == notificationOn) return@collect
                    notificationOn = on
                    // Сразу, без переподключения: пере-показываем последнее состояние.
                    lastShownText?.let { launch(Dispatchers.Main) { updateNotification(it) } }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            restoreTunnel()
            return START_STICKY
        }

        when (intent.action) {
            ACTION_PREPARE_AND_START -> {
                startPersistentForeground(createNotification("Запуск..."))
                val appContext = applicationContext
                TunnelManager.scope.launch {
                    val problem = runCatching { com.wdtt.client.lite.TunnelActions.prepareActive(appContext) }
                        .getOrElse { e -> if (e is kotlinx.coroutines.CancellationException) throw e else null }
                    launch(Dispatchers.Main) {
                        if (problem != null) {
                            TunnelControl.reportProblem(appContext, problem)
                            if (!TunnelManager.running.value) stopTunnel("не выбран профиль или нет ссылки на звонок")
                        } else {
                            onStartCommand(Intent(appContext, TunnelService::class.java).apply { action = "START_SAVED" }, 0, 0)
                        }
                    }
                }
            }
            "START", "START_FORCED", "START_SAVED" -> {
                val notification = createNotification("Запуск...")
                startPersistentForeground(notification)

                val appContext = applicationContext
                TunnelManager.scope.launch {
                    try {
                        val store = SettingsStore(appContext)
                        SettingsStore.awaitMigrations(appContext)
                        val basePeer = intent.getStringExtra("peer")?.takeIf { it.isNotEmpty() } ?: store.peer.first()
                        val manualPortsEnabled = store.manualPortsEnabled.first()
                        val connectionMode = SettingsStore.normalizeConnectionMode(
                            intent.getStringExtra("connection_mode")?.takeIf { it.isNotEmpty() }
                                ?: store.connectionMode.first()
                        )
                        val isRawTun = connectionMode == SettingsStore.CONNECTION_MODE_RAWTUN
                        val serverDtlsPort = if (manualPortsEnabled) store.serverDtlsPort.first() else 56000
                        // Raw и так всегда без DTLS (инвариант архитектуры, не опция) — если этот
                        // переключатель читать безусловно, сохранённое значение от классического
                        // VPN-режима "утекает" в rawtun: лишний -notls в cmd и лишняя плашка
                        // "[СЕТЬ] Транспорт: без DTLS" на экране логов при активном Raw.
                        val noDtlsEnabled = !isRawTun && store.noDtlsEnabled.first()
                        val serverDirectPort = if (manualPortsEnabled) store.serverDirectPort.first() else 56002
                        val serverRawPort = if (manualPortsEnabled) store.serverRawPort.first() else 56003
                        val effectiveServerPort = when {
                            isRawTun -> serverRawPort
                            noDtlsEnabled -> serverDirectPort
                            else -> serverDtlsPort
                        }
                        val peerWithPort = if (basePeer.isBlank()) basePeer
                            else if (isRawTun || noDtlsEnabled) PeerAddress.withPort(basePeer, effectiveServerPort)
                            else PeerAddress.ensurePort(basePeer, effectiveServerPort)
                        val vkAnonPath = SettingsStore.normalizeVkAnonPath(
                            intent.getStringExtra("vk_anon_path")?.takeIf { it.isNotEmpty() }
                                ?: store.vkAnonPath.first()
                        )
                        val goDnsArg = intent.getStringExtra("go_dns_arg")?.takeIf { it.isNotEmpty() }
                            ?: store.resolveGoDnsArg()
                        // 2.2.3: маскировка не выбирается — всегда «Голос+видео».
                        val obfsMode = SettingsStore.normalizeObfsMode(store.obfsMode.first())
                        val socksPort = SettingsStore.normalizeSocksPort(
                            intent.getIntExtra("socks_port", 0).takeIf { it > 0 }
                                ?: store.socksPort.first()
                        )
                        val socksAuthEnabled = if (intent.hasExtra("socks_auth_enabled")) {
                            intent.getBooleanExtra("socks_auth_enabled", false)
                        } else {
                            store.socksAuthEnabled.first()
                        }
                        val socksUsername = intent.getStringExtra("socks_username")
                            ?: store.socksUsername.first()
                        val socksPassword = intent.getStringExtra("socks_password")
                            ?: store.socksPassword.first()
                        
                        val params = TunnelParams(
                            peer = peerWithPort,
                            vkHashes = intent.getStringExtra("vk_hashes")?.takeIf { it.isNotEmpty() } ?: store.vkHashes.first(),
                            secondaryVkHash = intent.getStringExtra("secondary_vk_hash")?.takeIf { it.isNotEmpty() } ?: store.secondaryVkHash.first(),
                            workersPerHash = intent.getIntExtra("workers_per_hash", 0).takeIf { it > 0 } ?: store.workersPerHash.first(),
                            port = intent.getIntExtra("port", 0).takeIf { it > 0 } ?: store.listenPort.first(),
                            sni = intent.getStringExtra("sni")?.takeIf { it.isNotEmpty() } ?: store.sni.first(),
                            connectionPassword = intent.getStringExtra("connection_password")?.takeIf { it.isNotEmpty() } ?: store.connectionPassword.first(),
                            protocol = intent.getStringExtra("protocol")?.takeIf { it.isNotEmpty() } ?: store.protocol.first(),
                            captchaMode = sanitizeCaptchaMode(intent.getStringExtra("captcha_mode")?.takeIf { it.isNotEmpty() } ?: store.captchaMode.first()),
                            captchaSolveMethod = intent.getStringExtra("captcha_solve_method")?.takeIf { it.isNotEmpty() } ?: store.captchaSolveMethod.first(),
                            vkAuthMode = com.wdtt.client.lite.ChannelFallback.effective(intent.getStringExtra("vk_auth_mode")?.takeIf { it.isNotEmpty() } ?: store.vkAuthMode.first()),
                            vkAnonPath = vkAnonPath,
                            goDnsArg = goDnsArg,
                            obfsMode = obfsMode,
                            connectionMode = connectionMode,
                            socksPort = socksPort,
                            socksAuthEnabled = socksAuthEnabled,
                            socksUsername = socksUsername,
                            socksPassword = socksPassword,
                            noDtls = noDtlsEnabled,
                            turnTransport = store.turnTransport.first(),
                            turnHosts = store.turnHosts.first(),
                            detailedLogs = store.detailedLogs.first(),
                            diagKey = store.diagKey.first(),
                            diagPorts = diagPortsArg(basePeer, serverDtlsPort, serverDirectPort, serverRawPort)
                        )
                        launch(Dispatchers.Main) {
                            startTunnel(
                                params,
                                forceStart = intent.action == "START_FORCED" || intent.action == "START_SAVED"
                            )
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        launch(Dispatchers.Main) { stopTunnel("ошибка запуска: ${e.message}") }
                    }
                }
            }
            "STOP" -> stopTunnel(
                "кнопка «Отключить» в уведомлении",
                logged = intent.getBooleanExtra(TunnelControl.EXTRA_STOP_LOGGED, false),
            )
            "SWITCH_MODE" -> switchMode(intent.getStringExtra("connection_mode"))
            ACTION_NEXT_PROFILE -> switchToNextProfile()
            TunnelWatchdog.ACTION -> onWatchdog()
        }
        return START_STICKY
    }

    /** Кнопка «Сменить профиль» в уведомлении: следующий профиль по кругу и переподключение. */
    private fun switchToNextProfile() {
        val appContext = applicationContext
        TunnelManager.scope.launch {
            val store = SettingsStore(appContext)
            val profiles = runCatching { ProfilesStore(appContext).profiles.first() }.getOrDefault(emptyList())
            val current = store.currentProfileId.first()
            val nextId = NotificationFace.nextProfile(profiles.map { it.id }, current) ?: return@launch
            val next = profiles.first { it.id == nextId }
            store.saveCurrentProfile(next.id, next.name)
            com.wdtt.client.lite.RawLog.add("[КЛИЕНТ] Профиль сменён из уведомления: ${next.name}")
            launch(Dispatchers.Main) { TunnelControl.restart(appContext) }
        }
    }

    private fun restoreTunnel() {
        val notification = createNotification("Восстановление соединения...")
        startPersistentForeground(notification)
        
        val appContext = applicationContext
        TunnelManager.scope.launch {
            try {
                val store = SettingsStore(appContext)
                SettingsStore.awaitMigrations(appContext)
                val basePeer = store.peer.first()
                val manualPortsEnabled = store.manualPortsEnabled.first()
                val connectionModeRestore = SettingsStore.normalizeConnectionMode(store.connectionMode.first())
                val isRawTunRestore = connectionModeRestore == SettingsStore.CONNECTION_MODE_RAWTUN
                val serverDtlsPort = if (manualPortsEnabled) store.serverDtlsPort.first() else 56000
                val noDtlsEnabled = !isRawTunRestore && store.noDtlsEnabled.first()
                val serverDirectPort = if (manualPortsEnabled) store.serverDirectPort.first() else 56002
                val serverRawPort = if (manualPortsEnabled) store.serverRawPort.first() else 56003
                val effectiveServerPort = when {
                    isRawTunRestore -> serverRawPort
                    noDtlsEnabled -> serverDirectPort
                    else -> serverDtlsPort
                }
                val peerWithPort = if (basePeer.isBlank()) basePeer
                    else if (isRawTunRestore || noDtlsEnabled) PeerAddress.withPort(basePeer, effectiveServerPort)
                    else PeerAddress.ensurePort(basePeer, effectiveServerPort)
                val params = TunnelParams(
                    peer = peerWithPort,
                    vkHashes = store.vkHashes.first(),
                    secondaryVkHash = store.secondaryVkHash.first(),
                    workersPerHash = store.workersPerHash.first(),
                    port = store.listenPort.first(),
                    sni = store.sni.first(),
                    connectionPassword = store.connectionPassword.first(),
                    captchaMode = sanitizeCaptchaMode(store.captchaMode.first()),
                    captchaSolveMethod = store.captchaSolveMethod.first(),
                    vkAuthMode = com.wdtt.client.lite.ChannelFallback.effective(store.vkAuthMode.first()),
                    vkAnonPath = SettingsStore.normalizeVkAnonPath(store.vkAnonPath.first()),
                    goDnsArg = store.resolveGoDnsArg(),
                    obfsMode = SettingsStore.normalizeObfsMode(store.obfsMode.first()),
                    connectionMode = SettingsStore.normalizeConnectionMode(store.connectionMode.first()),
                    socksPort = SettingsStore.normalizeSocksPort(store.socksPort.first()),
                    socksAuthEnabled = store.socksAuthEnabled.first(),
                    socksUsername = store.socksUsername.first(),
                    socksPassword = store.socksPassword.first(),
                    noDtls = noDtlsEnabled,
                    turnTransport = store.turnTransport.first(),
                    turnHosts = store.turnHosts.first(),
                    detailedLogs = store.detailedLogs.first(),
                    diagKey = store.diagKey.first(),
                    diagPorts = diagPortsArg(basePeer, serverDtlsPort, serverDirectPort, serverRawPort)
                )
                if (params.peer.isNotEmpty() && (params.vkHashes.isNotEmpty() || com.wdtt.client.lite.ProxyLinks.isProxyLink(params.connectionPassword))) {
                    launch(Dispatchers.Main) {
                        startTunnel(params)
                    }
                } else {
                    launch(Dispatchers.Main) {
                        stopTunnel("в настройках нет сервера или ссылки на звонок")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                launch(Dispatchers.Main) {
                    stopTunnel("ошибка подготовки: ${e.message}")
                }
            }
        }
    }

    // ── Доверенные сети Wi‑Fi ───────────────────────────────────────────────────
    private var trustedCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var trustedOn = false
    private var trustedSettingsJob: Job? = null
    private var trustedEvalJob: Job? = null
    private var startGateJob: Job? = null
    private var lastWifiEventMs = 0L

    /**
     * Каждый старт проходит здесь: в доверенной сети Wi‑Fi подключение сразу встаёт на
     * паузу, без входа в VK и подъёма туннеля.
     */
    private fun startTunnel(params: TunnelParams, forceStart: Boolean = false) {
        watchTrustedWifi()
        startGateJob?.cancel()
        startGateJob = TunnelManager.scope.launch {
            val trusted = trustedSsidNow()
            launch(Dispatchers.Main) {
                if (trusted != null) enterTrustedPause(trusted) else launchTunnel(params, forceStart)
            }
        }
    }

    /** Доверенная сеть, в которой телефон сейчас, или null (выключено, другая сеть, имя неизвестно). */
    private suspend fun trustedSsidNow(): String? {
        val lite = com.wdtt.client.lite.LiteSettings(applicationContext)
        val ssids = lite.trustedSsids.first()
        if (!lite.trustedWifi.first() || ssids.isEmpty()) return null
        var wifi = com.wdtt.client.lite.TrustedWifi.read(applicationContext, requireBackground = false)
        // Wi‑Fi есть, а имени ещё нет: обычно оно приходит за секунды. Без фонового доступа
        // может не прийти вовсе — тогда старт не задерживаем.
        val canRead = com.wdtt.client.lite.TrustedWifi.hasBackgroundPermission(applicationContext)
        val deadline = System.currentTimeMillis() + com.wdtt.client.lite.TrustedWifi.SSID_WAIT_MS
        while (canRead && wifi.connected && wifi.problem == null && wifi.ssid.isBlank() && System.currentTimeMillis() < deadline) {
            delay(com.wdtt.client.lite.TrustedWifi.SSID_RETRY_MS)
            wifi = com.wdtt.client.lite.TrustedWifi.read(applicationContext, requireBackground = false)
        }
        return wifi.ssid.takeIf { wifi.ssidKnown && com.wdtt.client.lite.TrustedWifi.isTrusted(it, ssids) }
    }

    /** События Wi‑Fi и настройки ведут к одной проверке. */
    private fun watchTrustedWifi() {
        val cm = connectivityManager ?: getSystemService(ConnectivityManager::class.java) ?: return
        if (trustedCallback == null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    lastWifiEventMs = System.currentTimeMillis()
                    scheduleTrustedEval(
                        if (TunnelManager.trustedPause.value != null) com.wdtt.client.lite.TrustedWifi.EXIT_DELAY_MS
                        else com.wdtt.client.lite.TrustedWifi.ENTER_DELAY_MS,
                    )
                }

                override fun onLost(network: Network) {
                    lastWifiEventMs = System.currentTimeMillis()
                    scheduleTrustedEval(
                        if (TunnelManager.trustedPause.value != null) 1_500L else com.wdtt.client.lite.TrustedWifi.EXIT_DELAY_MS,
                    )
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    com.wdtt.client.lite.NetCallbackStats.event("trusted")
                    // Сила сигнала меняется часто: уже назначенную проверку не откладываем.
                    if (!trustedOn || TunnelManager.trustedPause.value != null || trustedEvalJob?.isActive == true) return
                    scheduleTrustedEval(com.wdtt.client.lite.TrustedWifi.ENTER_DELAY_MS)
                }
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching { cm.registerNetworkCallback(request, callback) }
                .onSuccess { trustedCallback = callback; com.wdtt.client.lite.NetCallbackStats.registered("trusted") }
        }
        if (trustedSettingsJob?.isActive != true) {
            val lite = com.wdtt.client.lite.LiteSettings(applicationContext)
            trustedSettingsJob = TunnelManager.scope.launch {
                kotlinx.coroutines.flow.combine(lite.trustedWifi, lite.trustedSsids) { on, list -> on to list }
                    .distinctUntilChanged()
                    .collect { (on, _) -> trustedOn = on; scheduleTrustedEval(0L) }
            }
        }
    }

    private fun unwatchTrustedWifi() {
        startGateJob?.cancel()
        trustedEvalJob?.cancel()
        trustedSettingsJob?.cancel()
        trustedSettingsJob = null
        trustedCallback?.let { cb ->
            runCatching { (connectivityManager ?: getSystemService(ConnectivityManager::class.java))?.unregisterNetworkCallback(cb) }
            com.wdtt.client.lite.NetCallbackStats.unregistered("trusted")
        }
        trustedCallback = null
    }

    private fun scheduleTrustedEval(delayMs: Long) {
        trustedEvalJob?.cancel()
        trustedEvalJob = TunnelManager.scope.launch {
            delay(delayMs)
            evaluateTrustedWifi()
        }
    }

    private suspend fun evaluateTrustedWifi() {
        val lite = com.wdtt.client.lite.LiteSettings(applicationContext)
        val enabled = lite.trustedWifi.first()
        val ssids = lite.trustedSsids.first()
        val wifi = com.wdtt.client.lite.TrustedWifi.read(applicationContext, requireBackground = false)
        val paused = TunnelManager.trustedPause.value != null
        val active = TunnelManager.running.value || TunnelManager.isConnecting.value
        when (com.wdtt.client.lite.TrustedWifi.decide(enabled, active, paused, wifi, ssids)) {
            com.wdtt.client.lite.TrustedWifi.Transition.Pause ->
                kotlinx.coroutines.withContext(Dispatchers.Main) { enterTrustedPause(wifi.ssid) }
            com.wdtt.client.lite.TrustedWifi.Transition.Resume ->
                kotlinx.coroutines.withContext(Dispatchers.Main) { resumeFromTrustedPause() }
            com.wdtt.client.lite.TrustedWifi.Transition.None -> {
                if (com.wdtt.client.lite.TrustedWifi.shouldLookAgain(
                        enabled, active, paused, wifi, ssids, System.currentTimeMillis() - lastWifiEventMs,
                    )
                ) {
                    scheduleTrustedEval(com.wdtt.client.lite.TrustedWifi.SSID_RETRY_MS)
                }
            }
        }
    }

    /** Туннель и VPN опущены, служба остаётся с уведомлением и ждёт выхода из сети. */
    private fun enterTrustedPause(ssid: String) {
        if (TunnelManager.trustedPause.value != null) return
        com.wdtt.client.lite.RawLog.add("[СЕТЬ] Доверенная сеть Wi‑Fi «$ssid»: подключение на паузе")
        TunnelManager.trustedPause.value = ssid
        updateJob?.cancel()
        networkRecoveryJob?.cancel()
        noNetworkPauseJob?.cancel()
        weakResumeJob?.cancel()
        pausedForWeakNetwork = false
        isTunnelPaused = false
        WhitelistProbe.stop()
        com.wdtt.client.lite.TrafficMeter.reset()
        com.wdtt.client.lite.EnergyStats.stop(applicationContext)
        CaptchaWebViewManager.onTunnelStop()
        TunnelManager.lastStopReason = "пауза в доверенной сети Wi‑Fi"
        TunnelManager.stop(force = true)
        TunnelWatchdog.cancel(applicationContext)
        releaseWakeLock()
        releaseWifiLock()
        updateNotification("Пауза: доверенная сеть «$ssid»")
    }

    private fun resumeFromTrustedPause() {
        if (TunnelManager.trustedPause.value == null) return
        com.wdtt.client.lite.RawLog.add("[СЕТЬ] Вышли из доверенной сети Wi‑Fi — подключаюсь")
        // Пока была пауза, VPN могло забрать другое приложение: не отнимаем.
        if (runCatching { android.net.VpnService.prepare(this) != null }.getOrDefault(true)) {
            stopTunnel("VPN занят другим приложением после паузы в доверенной сети")
            return
        }
        TunnelManager.trustedPause.value = null
        onStartCommand(Intent(applicationContext, TunnelService::class.java).apply { action = "START_SAVED" }, 0, 0)
    }

    private fun launchTunnel(params: TunnelParams, forceStart: Boolean = false) {
        // Учитываем и невалидированный Wi‑Fi: иначе через секунду VALIDATED
        // выглядит как «переход на Wi‑Fi» и стоп по опции убивает ручной старт.
        wasOnWifi = isUnderlyingWifiActive() || isUnderlyingWifiPresent()
        updateNotification("Подключение...")
        acquireWakeLock()
        acquireWifiLock()

        // Подготавливаем CaptchaWebViewManager (не создаёт WebView — просто сохраняет контекст)
        // Вызываем всегда — дёшево, а WebView создаётся на лету при каждом запросе капчи
        CaptchaWebViewManager.onTunnelStart(applicationContext)

        TunnelManager.start(this, params, isSwitching = false, forceStart = forceStart)
        startStatsUpdater()
        com.wdtt.client.lite.RawLog.add(TunnelWatchdog.describeBackground(applicationContext))
        TunnelWatchdog.warnIfRestricted(applicationContext)
        lastWatchdogAtElapsed = android.os.SystemClock.elapsedRealtime()
        TunnelWatchdog.schedule(applicationContext)
    }

    private var lastWatchdogAtElapsed = 0L

    /**
     * Будильник сторожа (раз в ~15 мин, и в Doze). Отмечает в журнале заморозку
     * приложения и поднимает VPN, если сеть уже есть, а он всё ещё на паузе.
     */
    private fun onWatchdog() {
        if (!TunnelManager.running.value) return
        val now = android.os.SystemClock.elapsedRealtime()
        val gapMin = if (lastWatchdogAtElapsed > 0L) (now - lastWatchdogAtElapsed) / 60_000L else 0L
        lastWatchdogAtElapsed = now
        TunnelWatchdog.schedule(applicationContext)
        if (gapMin >= 30) {
            TunnelManager.addNetworkLog("[СТОРОЖ] Проверка через $gapMin мин вместо 15 — система держала приложение замороженным")
        }
        if (isTunnelPaused && !pausedForWeakNetwork && activeNetworks.isNotEmpty()) {
            TunnelManager.addNetworkLog("[СТОРОЖ] Сеть есть, а VPN на паузе — возобновляю")
            noNetworkPauseJob?.cancel()
            isTunnelPaused = false
            recoveringFromNetworkLoss = true
            updateNotification("Переподключение...")
            scheduleNetworkReturnRecovery()
            return
        }
        if (!isTunnelPaused && activeNetworks.isNotEmpty() &&
            !TunnelManager.isReconnecting.value && !TunnelManager.hasRecentTransportActivity(5 * 60_000L)
        ) {
            val t = System.currentTimeMillis()
            if (t - lastNetworkRecoveryAttemptMs < 5 * 60_000L) return
            lastNetworkRecoveryAttemptMs = t
            TunnelManager.addNetworkLog("[СТОРОЖ] Туннель молчит больше 5 мин при живой сети — перезапускаю транспорт")
            TunnelManager.restartTransport("сторож: туннель молчит", force = true)
        }
    }

    /**
     * Смена режима (WG ↔ Raw) при включённом туннеле: сервис остаётся в
     * foreground, туннель останавливается и сразу поднимается заново с
     * сохранёнными настройками — как «Остановить» → «Подключить», но одним
     * нажатием. SOCKS5 сюда не попадает: ему не нужен VPN, а обратному
     * переходу нужно разрешение VPN — это делается обычной кнопкой.
     */
    private fun switchMode(rawMode: String?) {
        val mode = SettingsStore.normalizeConnectionMode(rawMode ?: return)
        if (mode == SettingsStore.CONNECTION_MODE_SOCKS) return
        val current = TunnelManager.currentConnectionMode()
        if (current == null || current == SettingsStore.CONNECTION_MODE_SOCKS) return
        if (current == mode) return
        val appContext = applicationContext
        TunnelManager.scope.launch {
            SettingsStore(appContext).saveConnectionMode(mode)
            launch(Dispatchers.Main) {
                val title = if (mode == SettingsStore.CONNECTION_MODE_RAWTUN) "Raw" else "WG"
                updateJob?.cancel()
                TunnelManager.lastStopReason = "переключение на $title"
                TunnelManager.stop(force = true)
                TunnelManager.beginConnecting("Переключаемся на $title…")
                updateNotification("Переключаемся на $title…")
                onStartCommand(Intent(appContext, TunnelService::class.java).apply { action = "START_SAVED" }, 0, 0)
            }
        }
    }

    private fun stopTunnel(reason: String, logged: Boolean = false) {
        if (!logged) TunnelControl.logStop(reason)
        unwatchTrustedWifi()
        TunnelManager.trustedPause.value = null
        TunnelWatchdog.cancel(applicationContext)
        noNetworkPauseJob?.cancel()
        updateJob?.cancel()
        WhitelistProbe.stop()
        com.wdtt.client.lite.TrafficMeter.reset()
        com.wdtt.client.lite.EnergyStats.stop(applicationContext)

        // Уничтожаем текущий WebView (если капча решается) и чистим контекст
        CaptchaWebViewManager.onTunnelStop()
        // 2.2.63: обход Wi‑Fi без интернета через мобильную — до следующего подключения не нужен.
        com.wdtt.client.lite.CellFallback.release(applicationContext, restart = false)

        TunnelManager.stop()
        releaseWakeLock()
        releaseWifiLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(TUNNEL_NOTIFICATION_ID)
        TunnelWidgetProvider.updateWidgetState(applicationContext, false, "Нажмите для подключения")
        QuickToggleTileService.requestTileUpdate(applicationContext)
        AppShortcuts.refreshAsync(applicationContext)
        stopSelf()
    }

    /**
     * Порты сервера для диагностики (go_client -diag-ports). Порт WG берём из
     * адреса профиля, если он там есть (ссылки бота кладут реальный порт),
     * иначе из настроек.
     */
    private fun diagPortsArg(basePeer: String, dtlsPort: Int, directPort: Int, rawPort: Int): String {
        val dtls = PeerAddress.port(basePeer) ?: dtlsPort
        return "dtls=$dtls,direct=$directPort,raw=$rawPort"
    }

    private var lastCapsCheckMs = 0L

    private fun resubscribeNetwork() {
        networkCallback?.let { cb ->
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
            com.wdtt.client.lite.NetCallbackStats.unregistered("main")
        }
        networkCallback = null
        setupNetworkCallback()
        unwatchTrustedWifi()
        watchTrustedWifi()
    }

    private fun setupNetworkCallback() {
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        activeNetworks.clear()
        
        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                val wasEmpty = activeNetworks.isEmpty()
                activeNetworks.add(network)
                rememberNetworkFingerprint(network)
                checkWifiStopOnTransition()
                if (wasEmpty) {
                    if (noNetworkPauseJob?.isActive == true) {
                        noNetworkPauseJob?.cancel()
                        noNetworkPauseJob = null
                        val gone = (System.currentTimeMillis() - networkLostAtMs) / 1000
                        TunnelManager.addNetworkLog("[СЕТЬ] Сеть вернулась через $gone с (${networkLabel(network)}) — туннель не останавливали")
                    }
                    if (isTunnelPaused) {
                        isTunnelPaused = false
                        pausedForWeakNetwork = false
                        weakResumeJob?.cancel()
                        Log.d("TunnelService", "Сеть появилась, возобновляем туннель")
                        recoveringFromNetworkLoss = true
                        updateNotification("Ожидание сети...")
                        scheduleNetworkReturnRecovery()
                    } else {
                        noteUnderlyingNetworkChange()
                    }
                } else {
                    noteUnderlyingNetworkChange()
                }
                checkWeakNetwork()
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                val lostLabel = networkLabel(network)
                activeNetworks.remove(network)
                networkFingerprints.remove(network)
                checkWifiStopOnTransition()
                if (activeNetworks.isEmpty() && TunnelManager.running.value && !isTunnelPaused) {
                    // Сеть часто пропадает на секунды (смена соты, сон модема). Клиента не
                    // останавливаем сразу: потоки переподключатся сами, когда она вернётся.
                    if (noNetworkPauseJob?.isActive != true) {
                        networkLostAtMs = System.currentTimeMillis()
                        TunnelManager.addNetworkLog("[СЕТЬ] Сеть пропала ($lostLabel) — жду ${NO_NETWORK_PAUSE_MS / 1000} с, клиент работает")
                        noNetworkPauseJob = TunnelManager.scope.launch(Dispatchers.Main) {
                            delay(NO_NETWORK_PAUSE_MS)
                            if (activeNetworks.isNotEmpty() || !TunnelManager.running.value || isTunnelPaused) return@launch
                            isTunnelPaused = true
                            recoveringFromNetworkLoss = true
                            lastUnderlyingFingerprint = ""
                            Log.d("TunnelService", "Сеть потеряна, приостанавливаем туннель")
                            TunnelManager.addNetworkLog("[ПАУЗА] Сети нет ${NO_NETWORK_PAUSE_MS / 1000} с — VPN на паузе до её появления")
                            TunnelManager.pause()
                            updateNotification("Ожидание сети...")
                        }
                    }
                } else {
                    noteUnderlyingNetworkChange()
                }
                checkWeakNetwork()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                super.onCapabilitiesChanged(network, networkCapabilities)
                com.wdtt.client.lite.NetCallbackStats.event("main")
                if (network !in activeNetworks) return
                com.wdtt.client.lite.EnergyStats.networkEvents.incrementAndGet()
                val prev = networkFingerprints[network]
                val next = networkCapabilityFingerprint(networkCapabilities)
                networkFingerprints[network] = next
                // 2.2.57: сила сигнала меняется по многу раз в секунду, и каждое такое
                // событие будило телефон. Без смены сети — не чаще раза в 30 с.
                val now = android.os.SystemClock.elapsedRealtime()
                if (prev == next && now - lastCapsCheckMs < 30_000L) return
                lastCapsCheckMs = now
                checkWifiStopOnTransition()
                if (prev != null && prev != next) {
                    noteUnderlyingNetworkChange()
                }
                checkWeakNetwork()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                super.onLinkPropertiesChanged(network, linkProperties)
                com.wdtt.client.lite.NetCallbackStats.event("main")
                if (network !in activeNetworks) return
                checkWifiStopOnTransition()
                noteUnderlyingNetworkChange()
            }
        }

        // ВАЖНО: Слушаем только реальные (не VPN) сети с доступом в интернет.
        // Иначе интерфейс VPN (tun0) считается активной сетью, и при "Режиме полёта" activeNetworks не падает до 0.
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
            
        connectivityManager?.registerNetworkCallback(request, networkCallback!!)
        com.wdtt.client.lite.NetCallbackStats.registered("main")
        wasOnWifi = isUnderlyingWifiPresent()
    }

    /**
     * Wi‑Fi для stop-on-Wi‑Fi: только валидированная сеть.
     * Иначе на OnePlus Wi‑Fi уже в activeNetworks до переключения трафика.
     */
    private fun isUnderlyingWifiActive(): Boolean {
        val cm = connectivityManager ?: return false
        return activeNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }

    /** Wi‑Fi уже всплыл, но ещё может быть без VALIDATED (момент перед стопом). */
    private fun isUnderlyingWifiPresent(): Boolean {
        val cm = connectivityManager ?: return false
        return activeNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    private fun networkCapabilityFingerprint(caps: NetworkCapabilities): String {
        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cell")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("eth")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
        }.joinToString("+")
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        return "$transports|validated=$validated|internet=$internet"
    }

    /** «Wi‑Fi», «мобильная» — для журнала. */
    private fun networkLabel(network: Network): String {
        val fp = networkFingerprints[network]
            ?: connectivityManager?.getNetworkCapabilities(network)?.let { networkCapabilityFingerprint(it) }
            ?: return "сеть"
        return when {
            fp.startsWith("wifi") -> "Wi‑Fi"
            fp.startsWith("cell") -> "мобильная"
            fp.startsWith("eth") -> "Ethernet"
            else -> "сеть"
        }
    }

    private fun rememberNetworkFingerprint(network: Network): String {
        val cm = connectivityManager ?: return ""
        val caps = cm.getNetworkCapabilities(network) ?: return ""
        val fingerprint = networkCapabilityFingerprint(caps)
        networkFingerprints[network] = fingerprint
        return fingerprint
    }

    private fun activeUnderlyingFingerprint(): String {
        val cm = connectivityManager ?: return ""
        return underlyingFingerprint(activeNetworks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return@mapNotNull null
            network.toString() to networkCapabilityFingerprint(caps)
        })
    }

    // ── Weak network (EDGE/2G): pause, resume on 3G+ or Wi-Fi ──
    private var pausedForWeakNetwork = false
    private var weakCheckJob: kotlinx.coroutines.Job? = null

    /**
     * Cellular generation of the data network: 2 (GPRS/EDGE), 3, 4, 5, or null when
     * unknown or not allowed (READ_PHONE_STATE not granted).
     */
    private fun cellularGeneration(): Int? {
        if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        val tm = getSystemService(android.telephony.TelephonyManager::class.java) ?: return null
        return when (runCatching { tm.dataNetworkType }.getOrNull()) {
            android.telephony.TelephonyManager.NETWORK_TYPE_GPRS,
            android.telephony.TelephonyManager.NETWORK_TYPE_EDGE,
            android.telephony.TelephonyManager.NETWORK_TYPE_CDMA,
            android.telephony.TelephonyManager.NETWORK_TYPE_1xRTT,
            android.telephony.TelephonyManager.NETWORK_TYPE_IDEN,
            android.telephony.TelephonyManager.NETWORK_TYPE_GSM -> 2
            android.telephony.TelephonyManager.NETWORK_TYPE_UMTS,
            android.telephony.TelephonyManager.NETWORK_TYPE_EVDO_0,
            android.telephony.TelephonyManager.NETWORK_TYPE_EVDO_A,
            android.telephony.TelephonyManager.NETWORK_TYPE_EVDO_B,
            android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA,
            android.telephony.TelephonyManager.NETWORK_TYPE_HSUPA,
            android.telephony.TelephonyManager.NETWORK_TYPE_HSPA,
            android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP,
            android.telephony.TelephonyManager.NETWORK_TYPE_EHRPD,
            android.telephony.TelephonyManager.NETWORK_TYPE_TD_SCDMA -> 3
            android.telephony.TelephonyManager.NETWORK_TYPE_LTE,
            android.telephony.TelephonyManager.NETWORK_TYPE_IWLAN -> 4
            android.telephony.TelephonyManager.NETWORK_TYPE_NR -> 5
            else -> null
        }
    }

    /**
     * EDGE/GPRS (tens of kbit/s): the tunnel only drains the battery there. Any
     * non-cellular network (Wi-Fi, Ethernet) is good. The network type comes from the
     * system when allowed; otherwise Android's bandwidth estimate decides, and an
     * unknown estimate (0) counts as good. The estimate alone stayed low on some
     * phones after a switch to 4G (nothing goes through a paused VPN), so the type
     * is preferred.
     */
    private fun underlyingNetworkIsWeak(): Boolean {
        val cm = connectivityManager ?: return false
        val caps = activeNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
        if (caps.isEmpty()) return false
        if (caps.any { !it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }) return false
        // Пауза только по достоверному типу сети (2G/EDGE). Раньше при отсутствии
        // разрешения READ_PHONE_STATE был откат на оценку пропускной способности
        // (linkDownstreamBandwidthKbps) — но пока VPN на паузе, трафика нет и оценка
        // залипает низкой: телефон уже на 4G+, а VPN висит в паузе и не возобновляется.
        // Поэтому при неизвестном типе сеть слабой НЕ считаем (нужен READ_PHONE_STATE
        // для надёжного определения — его запрашивает экран со «слабой сетью»).
        val gen = cellularGeneration() ?: return false
        return gen <= 2
    }

    private fun weakLabel(): String = if (cellularGeneration() == 2) "EDGE/2G" else "медленная сеть"

    private fun checkWeakNetwork() {
        // Capabilities change often (bandwidth estimates): let a running check finish
        // instead of restarting its 10 s wait every time.
        if (weakCheckJob?.isActive == true) return
        weakCheckJob = TunnelManager.scope.launch(kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            Log.w("TunnelService", "weak network check failed: ${e.message}")
        }) {
            if (!com.wdtt.client.lite.LiteSettings(applicationContext).pauseOnWeak.first()) {
                if (pausedForWeakNetwork) launch(Dispatchers.Main) { resumeAfterWeakNetwork() }
                return@launch
            }
            if (pausedForWeakNetwork || isTunnelPaused || !TunnelManager.running.value) return@launch
            if (!underlyingNetworkIsWeak()) return@launch
            // Short EDGE moments while switching cells should not pause the VPN.
            delay(10_000)
            if (!underlyingNetworkIsWeak() || isTunnelPaused || !TunnelManager.running.value) return@launch
            val label = weakLabel()
            launch(Dispatchers.Main) {
                pausedForWeakNetwork = true
                isTunnelPaused = true
                recoveringFromNetworkLoss = true
                lastUnderlyingFingerprint = ""
                TunnelManager.addNetworkLog("[СЕТЬ] Слабая сеть ($label) — VPN на паузе до 3G/4G/5G или Wi-Fi")
                TunnelManager.pause("Слабая сеть ($label). Подключусь сам на 3G/4G/5G или Wi-Fi.")
                updateNotification("Пауза: слабая сеть ($label)")
                startWeakResumeWatch()
            }
        }
    }

    /**
     * While paused for a weak network: look at the network every 5 s by itself.
     * Waiting for a network callback was not enough: a switch from EDGE to 4G often
     * sends none, and the VPN stayed paused on a good network.
     */
    private var weakResumeJob: kotlinx.coroutines.Job? = null

    private fun startWeakResumeWatch() {
        weakResumeJob?.cancel()
        weakResumeJob = TunnelManager.scope.launch {
            while (isActive && pausedForWeakNetwork) {
                delay(5_000)
                if (!TunnelManager.running.value) { pausedForWeakNetwork = false; return@launch }
                val enabled = com.wdtt.client.lite.LiteSettings(applicationContext).pauseOnWeak.first()
                if (activeNetworks.isNotEmpty() && (!enabled || !underlyingNetworkIsWeak())) {
                    launch(Dispatchers.Main) { resumeAfterWeakNetwork() }
                    return@launch
                }
            }
        }
    }

    private fun resumeAfterWeakNetwork() {
        if (!pausedForWeakNetwork) return
        pausedForWeakNetwork = false
        weakResumeJob?.cancel()
        if (!isTunnelPaused) return
        isTunnelPaused = false
        recoveringFromNetworkLoss = false
        TunnelManager.addNetworkLog("[СЕТЬ] Сеть стала лучше — возобновляю VPN")
        updateNotification("Переподключение...")
        // Straight to a reconnect: the old path waited for a "validated" network for
        // 25 s and then gave up for good, leaving the VPN dead on a good network.
        // Here it retries until the tunnel is up or the user disconnects.
        networkRecoveryJob?.cancel()
        networkRecoveryJob = TunnelManager.scope.launch {
            delay(2_000)
            for (attempt in 1..6) {
                if (!TunnelManager.running.value || isTunnelPaused) return@launch
                lastNetworkRecoveryAttemptMs = System.currentTimeMillis()
                TunnelManager.restartTransport("сеть стала лучше", force = true)
                delay(30_000)
                if (!TunnelManager.running.value || isTunnelPaused) return@launch
                if (TunnelManager.activeWorkers.value > 0 && TunnelManager.linkProblem.value == null) return@launch
                TunnelManager.addNetworkLog("[СЕТЬ] Туннель ещё не поднялся — повторяю (попытка ${attempt + 1})")
            }
        }
    }

    private fun noteUnderlyingNetworkChange() {
        val fingerprint = activeUnderlyingFingerprint()
        if (fingerprint.isEmpty()) return
        if (lastUnderlyingFingerprint.isEmpty()) {
            lastUnderlyingFingerprint = fingerprint
            return
        }
        if (fingerprint == lastUnderlyingFingerprint) return
        lastUnderlyingFingerprint = fingerprint
        WhitelistProbe.kick()
        handleNetworkChange()
    }

    private fun checkWifiStopOnTransition() {
        val nowOnWifi = isUnderlyingWifiPresent()
        val transitionedToWifi = nowOnWifi && !wasOnWifi
        wasOnWifi = nowOnWifi
        if (!transitionedToWifi || !TunnelManager.running.value) return

        TunnelManager.scope.launch {
            if (!SettingsStore(applicationContext).stopOnWifi.first()) return@launch
            Log.d("TunnelService", "Подключились к Wi‑Fi — отключаем туннель по настройке")
            TunnelManager.addNetworkLog("[СЕТЬ] Wi‑Fi: туннель отключён (опция «Отключать на Wi‑Fi»)")
            launch(Dispatchers.Main) { stopTunnel("подключился Wi‑Fi (настройка «Отключать на Wi‑Fi»)") }
        }
    }

    private fun handleNetworkChange() {
        TunnelManager.scope.launch {
            if (recoveringFromNetworkLoss) {
                scheduleNetworkReturnRecovery()
            } else {
                scheduleNetworkRecovery()
            }
        }
    }

    private fun scheduleNetworkReturnRecovery() {
        networkRecoveryJob?.cancel()
        networkRecoveryJob = TunnelManager.scope.launch {
            if (!TunnelManager.running.value || isTunnelPaused) return@launch
            TunnelManager.addNetworkLog("[СЕТЬ] Сеть появилась. Ждём подтверждения и стабилизации.")
            delay(5_000)
            // 2.2.8: при белых списках Android не подтверждает сеть (его проверка ходит
            // в Google, а он закрыт) — раньше тут молча сдавались, и VPN оставался на
            // паузе (журнал vivo 12.12, 05:34). Ждём подтверждение не дольше 10 с,
            // дальше подключаемся, если сеть вообще есть.
            if (!awaitUsableNetwork()) return@launch
            TunnelManager.reportNetType(this@TunnelService)
            recoveringFromNetworkLoss = false
            wasOnWifi = isUnderlyingWifiActive()
            performNetworkRecovery("сеть появилась")
        }
    }

    /** Событий «сеть изменилась» с последней записи в журнал (склеиваем). */
    private var networkChangeEvents = 0
    private val restartLimiter = com.wdtt.client.tunnel.RestartLimiter()

    private fun scheduleNetworkRecovery() {
        val pending = networkRecoveryJob?.isActive == true
        networkRecoveryJob?.cancel()
        networkChangeEvents++
        networkRecoveryJob = TunnelManager.scope.launch {
            if (!TunnelManager.running.value || isTunnelPaused) return@launch
            // 3–5 событий за пару секунд — одна смена сети: одна строка, один перезапуск.
            if (!pending) TunnelManager.addNetworkLog("[СЕТЬ] Сеть изменилась. Ждём стабилизации 5 с.")
            // Клиент не берёт новые креды на обрыв, пока решаем про перезапуск (2.2.0).
            TunnelManager.noteNetworkChanging()
            delay(5_000)
            if (!TunnelManager.running.value || isTunnelPaused ||
                System.currentTimeMillis() < wakeGraceUntilMs) return@launch
            if (!awaitUsableNetwork()) return@launch
            TunnelManager.reportNetType(this@TunnelService)
            val events = networkChangeEvents
            networkChangeEvents = 0
            // Недавно уже перезапускали, и туннель после этого работает —
            // повторная волна событий той же смены сети (журнал 09.12, 17:03:
            // два полных перезапуска за 25 с).
            val sinceLast = System.currentTimeMillis() - lastNetworkRecoveryAttemptMs
            if (sinceLast < 60_000L && TunnelManager.hasHealthyRestartSince(lastNetworkRecoveryAttemptMs)) {
                TunnelManager.addNetworkLog(
                    "[СЕТЬ] Сеть снова изменилась ($events соб.), но туннель после прошлого перезапуска ${sinceLast / 1000} с назад работает — не трогаю"
                )
                return@launch
            }
            performNetworkRecovery("смена сети", events)
        }
    }

    /**
     * Новая сеть: перезапускаем только транспорт (клиент Go с новыми кредами
     * и сокетами в новой сети), сам VPN Android живёт поверх любой сети и
     * остаётся. Раньше пересоздавался и VPN — дольше, и приложения в это
     * время теряли соединения.
     */
    private suspend fun performNetworkRecovery(reason: String, events: Int = 1) {
        if (!TunnelManager.running.value || isTunnelPaused || activeNetworks.isEmpty()) return
        val wait = restartLimiter.waitMs(android.os.SystemClock.elapsedRealtime())
        if (wait > 0L) {
            TunnelManager.addNetworkLog("[СЕТЬ] Сеть меняется часто: перезапуск через ${wait / 1000} с.")
            delay(wait)
            if (!TunnelManager.running.value || isTunnelPaused || activeNetworks.isEmpty()) return
        }
        restartLimiter.note(android.os.SystemClock.elapsedRealtime())
        lastNetworkRecoveryAttemptMs = System.currentTimeMillis()
        updateNotification("Переподключение...")
        TunnelManager.addNetworkLog(
            "[СЕТЬ] Новая сеть (${connectivityManager?.activeNetwork?.let { networkLabel(it) } ?: "сеть"}${if (events > 1) ", событий: $events" else ""}): перезапускаю транспорт, VPN остаётся."
        )
        com.wdtt.client.lite.AutoPower.apply(this, reconnect = false)
        TunnelManager.restartTransport(reason, force = true)
    }

    /**
     * Ждёт, пока Android подтвердит сеть, но не дольше [UNVALIDATED_WAIT_MS]. Сеть есть,
     * но не подтверждена (белые списки: проверка Android ходит в закрытый Google) —
     * всё равно true: VK в белых списках открыт. false — туннель выключили, поставили
     * на паузу или сети нет совсем.
     */
    private suspend fun awaitUsableNetwork(): Boolean {
        val deadline = System.currentTimeMillis() + UNVALIDATED_WAIT_MS
        while (!hasValidatedUnderlyingNetwork() && System.currentTimeMillis() < deadline) {
            if (!TunnelManager.running.value || isTunnelPaused) return false
            delay(1_000)
        }
        if (!TunnelManager.running.value || isTunnelPaused || activeNetworks.isEmpty()) return false
        if (!hasValidatedUnderlyingNetwork()) {
            TunnelManager.addNetworkLog(
                "[СЕТЬ] Android не подтвердил сеть за ${UNVALIDATED_WAIT_MS / 1000} с (белые списки?) — подключаюсь всё равно"
            )
        }
        return true
    }

    private fun hasValidatedUnderlyingNetwork(): Boolean {
        val cm = connectivityManager ?: return false
        return activeNetworks.any { network ->
            cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
    }

    private fun setupScreenStateReceiver() {
        deviceWasInteractive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        TunnelManager.setScreenOn(deviceWasInteractive)
        if (!deviceWasInteractive) screenOffAtMs = System.currentTimeMillis()
        screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        deviceWasInteractive = false
                        TunnelManager.setScreenOn(false)
                        screenOffAtMs = System.currentTimeMillis()
                        wakeRecoveryJob?.cancel()
                        wakeRecoveryJob = null
                        wakeGraceUntilMs = 0L
                        TunnelManager.addNetworkLog("[СОН] Экран выключен. Не перезапускаем VPN из-за фоновых событий сети.")
                        startBatterySaver()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        deviceWasInteractive = true
                        TunnelManager.setScreenOn(true)
                        stopBatterySaver()
                        val now = System.currentTimeMillis()
                        val screenOffDurationMs = if (screenOffAtMs > 0L) now - screenOffAtMs else 0L
                        screenOffAtMs = 0L
                        scheduleWakeRecovery(screenOffDurationMs)
                    }
                }
            }
        }
        registerReceiver(screenStateReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        setupPowerSaveReceiver()
    }

    private var powerSaveReceiver: BroadcastReceiver? = null

    private var autoPowerJob: kotlinx.coroutines.Job? = null
    private var bypassJob: kotlinx.coroutines.Job? = null

    /**
     * Энергосбережение Android (на vivo включается само при низком заряде)
     * замораживает фоновые приложения, VPN тоже. Пишем в журнал, когда оно
     * включается и выключается и сколько было батареи (журнал 09.12, 21:48).
     */
    private fun setupPowerSaveReceiver() {
        powerSaveReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                val bm = getSystemService(android.os.BatteryManager::class.java)
                val pct = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                TunnelManager.addNetworkLog(
                    if (pm.isPowerSaveMode) {
                        "[СИСТЕМА] Включено энергосбережение Android (батарея $pct%) — система может замораживать VPN"
                    } else {
                        "[СИСТЕМА] Энергосбережение Android выключено (батарея $pct%)"
                    }
                )
            }
        }
        registerReceiver(powerSaveReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        autoPowerJob = TunnelManager.startAutoWatch(applicationContext)
        bypassJob = TunnelManager.startBypassWatch(applicationContext)
    }

    /**
     * После пробуждения потоки сами проверяют себя (go_client/liveness.go):
     * при включении экрана каждый сразу шлёт keepalive, мёртвые снимаются
     * за несколько секунд и переподнимаются, живые остаются. Поэтому здесь
     * только страховка: если через 25 с не ожило ничего — перезапускаем
     * транспорт. Раньше Raw после минуты сна перезапускался всегда, а это
     * ~6 с без связи и пачка запросов кредов к VK на каждое включение экрана.
     */
    private fun scheduleWakeRecovery(screenOffDurationMs: Long) {
        wakeRecoveryJob?.cancel()
        wakeGraceUntilMs = System.currentTimeMillis() + 30_000L
        wakeRecoveryJob = TunnelManager.scope.launch {
            if (!TunnelManager.running.value || isTunnelPaused) return@launch
            TunnelManager.addNetworkLog(
                "[СОН] Устройство проснулось (экран был выключен ${screenOffDurationMs / 1000} с); потоки проверяют себя сами."
            )
            delay(25_000)
            if (!deviceWasInteractive || !TunnelManager.running.value || isTunnelPaused || activeNetworks.isEmpty()) return@launch
            if (TunnelManager.hasRecentTransportActivity(45_000L)) {
                TunnelManager.addNetworkLog("[СОН] Туннель работает после пробуждения.")
                return@launch
            }
            // 2.2.61: после смены соты сеть бывает мертва 1–2 минуты (журнал 27.12, 15:46).
            // Перезапуск без интернета только убивает клиента, который сам ждёт сеть.
            if (!com.wdtt.client.lite.InternetCheck.direct()) {
                TunnelManager.addNetworkLog("[СОН] Интернета нет — жду сеть, клиент работает.")
                val back = com.wdtt.client.lite.InternetCheck.waitFor(120_000L)
                if (back) delay(12_000)
                if (!deviceWasInteractive || !TunnelManager.running.value || isTunnelPaused || activeNetworks.isEmpty()) return@launch
                if (back && TunnelManager.hasRecentTransportActivity(45_000L)) {
                    TunnelManager.addNetworkLog("[СОН] Интернет вернулся, туннель работает без перезапуска.")
                    return@launch
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastNetworkRecoveryAttemptMs < 120_000L) return@launch
            lastNetworkRecoveryAttemptMs = now
            updateNotification("Восстановление после сна...")
            TunnelManager.addNetworkLog("[СОН] Туннель не ожил после пробуждения. Перезапускаем транспорт.")
            TunnelManager.restartTransport("пробуждение после сна", force = true)
        }
    }

    private fun sanitizeCaptchaMode(mode: String?): String {
        return when (mode?.lowercase()) {
            "auto" -> "auto"
            "rjs" -> "rjs"
            "wv" -> "wv"
            else -> "auto"
        }
    }


    /**
     * Screen off: when nothing has been transferred for a minute, the CPU and Wi-Fi
     * locks are released so the phone can sleep; traffic or the screen takes them back.
     */
    private fun startBatterySaver() {
        batterySaverJob?.cancel()
        batterySaverJob = TunnelManager.scope.launch {
            if (!com.wdtt.client.lite.LiteSettings(applicationContext).batterySaver.first()) return@launch
            var idleChecks = 0
            while (isActive && !deviceWasInteractive && TunnelManager.running.value) {
                delay(30_000)
                val busy = TunnelManager.downActive.value || TunnelManager.upActive.value
                if (busy) {
                    idleChecks = 0
                    if (locksReleasedForSaving) {
                        locksReleasedForSaving = false
                        acquireWakeLock(); acquireWifiLock()
                        TunnelManager.addNetworkLog("[СОН] Идёт передача данных: экономия приостановлена.")
                    }
                } else if (++idleChecks >= 2 && !locksReleasedForSaving) {
                    locksReleasedForSaving = true
                    releaseWakeLock(); releaseWifiLock()
                    TunnelManager.addNetworkLog("[СОН] Экономия батареи: телефону разрешено засыпать.")
                }
            }
        }
    }

    private fun stopBatterySaver() {
        batterySaverJob?.cancel()
        batterySaverJob = null
        if (locksReleasedForSaving) {
            locksReleasedForSaving = false
            if (TunnelManager.running.value) { acquireWakeLock(); acquireWifiLock() }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "wdtt:tunnel_cpu"
        ).apply { 
            setReferenceCounted(false)
            acquire() 
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        
        // Используем WIFI_MODE_FULL_LOW_LATENCY для Android 10+, 
        // это предотвращает отключение радиомодуля при выключенном экране
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        
        wifiLock = wm.createWifiLock(mode, "wdtt:wifi_perf").apply { 
            setReferenceCounted(false)
            acquire() 
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        wakeLock = null
    }

    private fun releaseWifiLock() {
        if (wifiLock?.isHeld == true) {
            wifiLock?.release()
        }
        wifiLock = null
    }

    private fun startStatsUpdater() {
        updateJob?.cancel()
        updateJob = TunnelManager.scope.launch(Dispatchers.Main) {
            // Сторож следит за пропажей уже поднятого VPN-интерфейса, а не за его
            // отсутствием во время подключения (капча, VK-креды и т.д.).
            var wasEverUp = false
            // Белые списки оператора: проверка мимо VPN, пока туннель работает.
            WhitelistProbe.start(applicationContext, TunnelManager.scope)
            // Статистика энергопотребления для журнала: точка раз в 5 минут.
            com.wdtt.client.lite.EnergyStats.start(applicationContext, TunnelManager.scope)
            delay(1000)

            val reconnectObserver = launch {
                TunnelManager.isReconnecting.collectLatest { reconnecting ->
                    if (reconnecting && TunnelManager.running.value && !isTunnelPaused) {
                        updateNotification("Переподключение...")
                    }
                }
            }

            try {
                while (isActive) {
                    if (!TunnelManager.running.value && !isTunnelPaused) {
                        if (TunnelManager.isReconnecting.value || TunnelManager.transportRestartInProgress) {
                            delay(2000)
                            continue
                        }
                        // Старт ещё идёт (вход по аккаунту VK, DNS, капча…) — FGS нельзя убивать,
                        // иначе Android снимает уведомление и усыпляет приложение.
                        if (TunnelManager.isConnecting.value) {
                            val connectingText = TunnelManager.stats.value.trim().ifEmpty { "Подключение..." }
                            updateNotification(connectingText)
                            delay(2000)
                            continue
                        }
                        // Туннель полностью остановлен (не на паузе) — убиваем сервис
                        stopSelf()
                        break
                    }
                    if (TunnelManager.running.value && !isTunnelPaused && !TunnelManager.isSocksModeActive()) {
                        val helper = WireGuardHelper(applicationContext)
                        when (helper.watchdogState()) {
                            WireGuardHelper.WatchdogState.UP -> wasEverUp = true
                            WireGuardHelper.WatchdogState.DISABLED_BY_EMPTY_WHITELIST -> Unit
                            WireGuardHelper.WatchdogState.DOWN -> {
                                if (wasEverUp) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastVpnReconnectAttemptMs >= 15_000) {
                                        lastVpnReconnectAttemptMs = now
                                        Log.w(
                                            "TunnelService",
                                            "VPN-интерфейс пропал — пробуем переподключение"
                                        )
                                        updateNotification("Переподключение VPN...")
                                        TunnelManager.reconnectAll("пропал VPN-интерфейс")
                                        wasEverUp = false
                                    }
                                }
                            }
                        }
                    }
                    if (!isTunnelPaused && !TunnelManager.isReconnecting.value) {
                        updateNotification(buildTunnelNotificationText())
                    }
                    // Скорость для виджета (2.1.8); виджет перерисовываем раз в 4 с при включённом экране.
                    run {
                        val uid = android.os.Process.myUid()
                        com.wdtt.client.lite.TrafficMeter.sample(
                            android.net.TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L),
                            android.net.TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L),
                            android.os.SystemClock.elapsedRealtime(),
                        )
                        widgetTick = !widgetTick
                        val pm = getSystemService(android.os.PowerManager::class.java)
                        if (widgetTick && pm?.isInteractive == true) TunnelWidgetProvider.refresh(applicationContext)
                    }
                    // 2.2.22: экран выключен — уведомление и проверки раз в 10 с, а не 2 с.
                    delay(if (TunnelManager.statsSlow) 20_000L else 2000L)
                }
            } finally {
                reconnectObserver.cancel()
            }
        }
    }

    // Статус белых списков — в заголовке рядом с «OBS» (2.1.8), а не в тексте.
    private fun buildTunnelNotificationText(): String = buildTunnelStatsText()

    /** Белые списки в текущей сети (на Wi‑Fi — в мобильной, если её проверили). */
    private fun whitelistShown(): Boolean = WhitelistProbe.shown() == WhitelistProbe.Status.WHITELIST

    private fun whitelistState(): Boolean? = when (WhitelistProbe.shown()) {
        WhitelistProbe.Status.WHITELIST -> true
        WhitelistProbe.Status.OPEN -> false
        else -> null
    }

    private fun notificationTitle(winter: Boolean): String {
        return NotificationFace.title(whitelistState(), TunnelManager.routeDirect, TunnelManager.routeVia, winter)
    }

    private fun stateIcon(state: NotificationFace.State): Int = when (state) {
        NotificationFace.State.CONNECTED -> R.drawable.ic_stat_connected
        NotificationFace.State.CONNECTING -> R.drawable.ic_stat_connecting
        NotificationFace.State.RESTORING -> R.drawable.ic_stat_restoring
        NotificationFace.State.WAITING -> R.drawable.ic_stat_waiting
        NotificationFace.State.PAUSED -> R.drawable.ic_stat_paused
    }

    @Volatile private var promotedLogged = false

    /** Android 16: «живое» уведомление вверху экрана, если система разрешает. */
    private fun requestPromoted(builder: NotificationCompat.Builder) {
        if (Build.VERSION.SDK_INT < 36) return
        // Notification.EXTRA_REQUEST_PROMOTED_ONGOING (API 36); compileSdk ниже — ключ строкой.
        builder.extras.putBoolean("android.requestPromotedOngoing", true)
        if (!promotedLogged) {
            promotedLogged = true
            val nm = getSystemService(android.app.NotificationManager::class.java)
            val can = runCatching {
                nm.javaClass.getMethod("canPostPromotedNotifications").invoke(nm) as Boolean
            }.getOrNull()
            com.wdtt.client.lite.RawLog.add(
                when (can) {
                    true -> "[УВЕДОМЛЕНИЕ] Android 16: живое уведомление разрешено"
                    false -> "[УВЕДОМЛЕНИЕ] Android 16: живое уведомление выключено в настройках системы"
                    null -> "[УВЕДОМЛЕНИЕ] Android 16: не удалось узнать, разрешено ли живое уведомление"
                }
            )
        }
    }

    private fun buildTunnelStatsText(): String {
        val socks = TunnelManager.activeSocksListenAddress()
        if (socks != null) {
            val statsText = TunnelManager.stats.value.trim()
            return when {
                statsText.isEmpty() || statsText == "Ожидание данных..." || statsText.startsWith("SOCKS") ->
                    "SOCKS $socks"
                else -> "$statsText · $socks"
            }
        }
        val statsText = TunnelManager.stats.value.trim()
        return when {
            statsText.isEmpty() -> "Туннель активен"
            statsText == "Ожидание данных..." -> "Туннель активен"
            else -> statsText
        }
    }

    private fun createNotificationChannel() {
        NotificationHelper.ensureTunnelChannel(this)
    }

    /** «Уведомление о подключении» в настройках; читается из LiteSettings в onCreate. */
    @Volatile private var notificationOn = true

    private fun createNotification(text: String, actionName: String = "STOP", actionTitle: String = "Отключить"): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        if (!notificationOn) {
            // Android требует уведомление у работающей службы: оставляем пустую строку
            // с именем приложения, без состояния и кнопки, на канале наименьшей важности.
            NotificationHelper.ensureQuietChannel(this)
            return NotificationCompat.Builder(this, NotificationHelper.QUIET_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_connected)
                .setOngoing(true)
                .setLocalOnly(true)
                .setContentIntent(openIntent)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setSilent(true)
                .setShowWhen(false)
                .build()
        }
        
        val stopIntent = PendingIntent.getService(
            this, if (actionName == "STOP") 1 else 2,
            Intent(this, TunnelService::class.java).apply { action = actionName },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val winter = com.wdtt.client.ui.winter.Winter.active(this)
        val state = NotificationFace.state(text, TunnelManager.isConnecting.value && !TunnelManager.running.value)
        val title = notificationTitle(winter)
        val since = TunnelManager.connectedSinceMs.value
        // Экран блокировки: только состояние, без цифр и имени профиля.
        val public = NotificationCompat.Builder(this, TUNNEL_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(stateIcon(state))
            .setContentTitle("ОБС")
            .setContentText(NotificationFace.stateWords(state))
            .build()
        return NotificationCompat.Builder(this, TUNNEL_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(
                // 2.2.17: «Работают белые списки» — оранжевым.
                if (title.startsWith(NotificationFace.WL_ON)) android.text.SpannableString(title).apply {
                    setSpan(android.text.style.ForegroundColorSpan(NotificationFace.WL_ON_COLOR), 0, NotificationFace.WL_ON.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else title
            )
            .setSmallIcon(stateIcon(state))
            .setPublicVersion(public)
            .apply {
                // 2.2.15: «Работают БС»/«Нет БС» в заголовке, ниже — путь трафика, затем трафик и пинг.
                val wl = whitelistState()
                val body = NotificationFace.body(state, text)
                setContentText(NotificationFace.text(wl, TunnelManager.routeDirect, TunnelManager.routeVia, body))
                setStyle(NotificationCompat.BigTextStyle().bigText(
                    NotificationFace.text(wl, TunnelManager.routeDirect, TunnelManager.routeVia, body, "\n")))
                if (whitelistShown()) setColor(NotificationFace.WHITELIST_COLOR)
                // Сменить профиль, не открывая приложение (2.2.13, как в RawlineMobile).
                if (actionName == "STOP" && TunnelManager.profileCount >= 2 && state != NotificationFace.State.CONNECTING) {
                    addAction(R.drawable.ic_stat_restoring, "Сменить профиль", PendingIntent.getService(
                        this@TunnelService, 3,
                        Intent(this@TunnelService, TunnelService::class.java).apply { action = ACTION_NEXT_PROFILE },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ))
                }
                if (state == NotificationFace.State.CONNECTING || state == NotificationFace.State.RESTORING) setProgress(0, 0, true)
                requestPromoted(this)
            }
            .apply { if (winter) setLargeIcon(com.wdtt.client.ui.winter.Winter.notificationPicture()) }
            .setOngoing(true)
            .setLocalOnly(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stop, actionTitle, stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFAULT)
            // ВАЖНО: Делаем уведомление публичным (видимым на локскрине)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // Категория SERVICE помогает системе понять важность
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            // Подключено: время сессии считает сама система (без лишних обновлений).
            .setShowWhen(state == NotificationFace.State.CONNECTED && since > 0)
            .setUsesChronometer(state == NotificationFace.State.CONNECTED && since > 0)
            .setWhen(if (since > 0) since else System.currentTimeMillis())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    private fun startPersistentForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(TUNNEL_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(TUNNEL_NOTIFICATION_ID, notification)
        }
    }

    private var lastPostedTitle: String? = null
    private var lastPostedState: NotificationFace.State? = null
    private var lastPostedAtMs = 0L

    private fun updateNotification(text: String) {
        // Ключ с заголовком: смена белых списков меняет только заголовок.
        val title = "$notificationOn|${notificationTitle(com.wdtt.client.ui.winter.Winter.active(this))}|${whitelistState()}|${TunnelManager.profileCount}"
        val state = NotificationFace.state(text, TunnelManager.isConnecting.value && !TunnelManager.running.value)
        val now = android.os.SystemClock.elapsedRealtime()
        lastShownText = text
        val screenOn = (getSystemService(POWER_SERVICE) as? PowerManager)?.isInteractive != false
        if (!NotificationFace.shouldPost(lastPostedTitle, lastNotificationText, lastPostedState, lastPostedAtMs, title, text, state, now, screenOn)) return
        lastPostedTitle = title
        lastPostedState = state
        lastPostedAtMs = now
        lastNotificationText = text
        val notification = createNotification(text)
        // Обновляем через startForeground — так надёжнее на Android 13+ и китайских прошивках.
        startPersistentForeground(notification)
        TunnelWidgetProvider.updateWidgetState(applicationContext, TunnelManager.running.value, text)
        QuickToggleTileService.requestTileUpdate(applicationContext)
        AppShortcuts.refreshAsync(applicationContext)
    }

    /** 2.2.21: смена соты в мобильной сети — клиент сразу проверяет потоки. */
    private var lastCellChangeMs = 0L
    private val cellWatcher by lazy {
        CellWatcher(this) { what ->
            val now = System.currentTimeMillis()
            if (now - lastCellChangeMs < 3_000L) return@CellWatcher
            if (!TunnelManager.running.value || isTunnelPaused) return@CellWatcher
            if (NetTypeProbe.current(this) != NetTypeProbe.CELL) return@CellWatcher
            lastCellChangeMs = now
            TunnelManager.noteCellChange(what)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cellWatcher.stop()
        networkRecoveryJob?.cancel()
        wakeRecoveryJob?.cancel()
        noNetworkPauseJob?.cancel()
        screenStateReceiver?.let { unregisterReceiver(it) }
        powerSaveReceiver?.let { runCatching { unregisterReceiver(it) } }
        autoPowerJob?.cancel()
        bypassJob?.cancel()
        networkCallback?.let {
            connectivityManager?.unregisterNetworkCallback(it)
            com.wdtt.client.lite.NetCallbackStats.unregistered("main")
        }
        com.wdtt.client.lite.NetCallbackStats.resubscribe = null
        stopTunnel("система остановила службу VPN")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** Prepares the active profile inside the service, then starts the tunnel. */
        const val ACTION_PREPARE_AND_START = "PREPARE_AND_START"
        const val ACTION_NEXT_PROFILE = "NEXT_PROFILE"
        /** Сколько ждать возврата сети, прежде чем ставить VPN на паузу. */
        const val NO_NETWORK_PAUSE_MS = 20_000L
        /** Сколько ждать, пока Android подтвердит вернувшуюся сеть (2.2.8). */
        const val UNVALIDATED_WAIT_MS = 10_000L
    }
}
