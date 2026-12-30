package com.wdtt.client.lite

import android.content.Context
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.TunnelControl
import com.wdtt.client.TunnelManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * «Авто» on the profiles tab: when the active profile does not work for
 * [BAD_FOR_MS], connect the next one in the user's order, and so on round
 * and round, until one works or the user disconnects. The profile it left
 * is remembered and taken back as soon as it answers again ([HomeReturn]).
 *
 * "Works" means the tunnel is up and something comes back: a ping (keepalive
 * answers or the key's real-delay check) or downloaded traffic.
 */
object AutoSwitch {
    const val BAD_FOR_MS = 15_000L
    /** After a switch the new profile gets this long before it is judged. */
    private const val SETTLE_MS = 5_000L
    /** Тик раз в секунду; больше этого между тиками — приложение было заморожено. */
    private const val FROZEN_GAP_MS = 5_000L
    /** Дольше этого проверка сервера не держит переключение. */
    private const val CHECK_HOLD_MS = 40_000L
    /** После вердикта «нет интернета» / «сбой DNS» профиль не судим столько. */
    private const val NO_NET_HOLD_MS = 30_000L

    private var job: Job? = null

    /**
     * Сервер недоступен и напрямую: переключить профиль сразу, не ждать 15 с.
     * Хранит id профиля, о котором вывод: к другому профилю он не относится.
     */
    @Volatile private var switchNowFor: String? = null
    @Volatile private var lastServerCheckMs = 0L
    /** Идёт проверка сервера: таймер не переключает, пока она не скажет своё. */
    @Volatile private var checkPendingUntil = 0L
    /** Вердикт «нет интернета / DNS»: профиль ни при чём, не судим до этого времени. */
    @Volatile private var holdUntil = 0L
    // До этого момента профиль поднимается после перезапуска — не переключаем.
    @Volatile private var settleUntil = 0L

    private val home = HomeReturn()
    @Volatile private var homeCheckRunning = false

    /**
     * Клиент сообщил, что стоит весь туннель (строка «[ТУННЕЛЬ] Стоит весь
     * туннель» или «Нет ни одного рабочего потока»), — с любой причиной.
     * Проверяем мимо VPN и сервер, и интернет:
     *  - сервер отвечает — трафик не пропускает VK, клиент возьмёт свежие креды;
     *  - имя сервера не находится — сбой DNS или сети, ничего не переключаем;
     *  - сервер молчит, интернет есть — сервер недоступен, «Авто» переключает сразу;
     *  - нет и интернета — профиль ни при чём, ничего не переключаем.
     * Пока проверка идёт, 15-секундный таймер профиль не переключает: в журнале
     * 11.12 (17:34) он успел переключить, а вывод проверки, пришедший позже,
     * сменил уже следующий профиль.
     */
    fun onTunnelStalled(context: Context, peer: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastServerCheckMs < 120_000L) return
        lastServerCheckMs = now
        checkPendingUntil = now + CHECK_HOLD_MS
        val app = context.applicationContext
        TunnelManager.scope.launch {
            try {
                val checkedId = runCatching { SettingsStore(app).currentProfileId.first() }.getOrDefault("")
                val reach = if (peer.isNotBlank()) ProfileStatusClient.directReach(peer)
                else ProfileStatusClient.DirectReach.NO_ANSWER
                val serverOk = reach == ProfileStatusClient.DirectReach.OK
                val internetOk = serverOk || InternetCheck.direct()
                val verdict = stallVerdict(reach, internetOk,
                    whitelist = com.wdtt.client.WhitelistProbe.status.value == com.wdtt.client.WhitelistProbe.Status.WHITELIST)
                when (verdict) {
                    StallVerdict.SERVER_OK -> TunnelManager.addNetworkLog(
                        "[СЕРВЕР] Напрямую сервер отвечает — трафик не пропускает VK; клиент берёт свежие креды"
                    )
                    StallVerdict.NO_INTERNET -> {
                        holdUntil = android.os.SystemClock.elapsedRealtime() + NO_NET_HOLD_MS
                        TunnelManager.addNetworkLog(
                            "[СЕТЬ] Интернета нет и мимо VPN: сеть подключена, но не пропускает трафик (VK, Яндекс, сервер молчат). Профиль не переключаю"
                        )
                        // 2.2.63: на Wi‑Fi без интернета — туннель через мобильную сеть.
                        CellFallback.onNoInternet(app)
                    }
                    StallVerdict.DNS_FAILED -> {
                        holdUntil = android.os.SystemClock.elapsedRealtime() + NO_NET_HOLD_MS
                        TunnelManager.addNetworkLog(
                            "[СЕТЬ] Имя сервера «${com.wdtt.client.PeerAddress.host(peer)}» не находится через DNS — " +
                                "сбой DNS или сети, а не сервера. Профиль не переключаю"
                        )
                    }
                    StallVerdict.WHITELIST -> TunnelManager.addNetworkLog(
                        "[СЕРВЕР] Белые списки: напрямую сервер не проверить, интернет есть"
                    )
                    StallVerdict.SERVER_DOWN -> {
                        val auto = runCatching {
                            LiteSettings(app).autoSwitch.first() || pingSwitchGroup(app, checkedId) != null
                        }.getOrDefault(false)
                        val currentId = runCatching { SettingsStore(app).currentProfileId.first() }.getOrDefault("")
                        val stale = currentId != checkedId
                        TunnelManager.addNetworkLog(
                            "[СЕРВЕР] Интернет есть, а сервер не отвечает и напрямую — сервер недоступен" +
                                when {
                                    !auto -> ""
                                    stale -> "; профиль уже сменён — вывод к нему не применяю"
                                    else -> ", «Авто» переключает профиль"
                                }
                        )
                        if (auto && !stale) switchNowFor = checkedId
                    }
                }
            } finally {
                checkPendingUntil = 0L
            }
        }
    }

    enum class StallVerdict { SERVER_OK, NO_INTERNET, DNS_FAILED, WHITELIST, SERVER_DOWN }

    /** Вывод по проверке сервера напрямую и интернета мимо VPN. */
    internal fun stallVerdict(reach: ProfileStatusClient.DirectReach, internetOk: Boolean, whitelist: Boolean): StallVerdict =
        when {
            reach == ProfileStatusClient.DirectReach.OK -> StallVerdict.SERVER_OK
            !internetOk -> StallVerdict.NO_INTERNET
            reach == ProfileStatusClient.DirectReach.NO_DNS -> StallVerdict.DNS_FAILED
            whitelist -> StallVerdict.WHITELIST
            else -> StallVerdict.SERVER_DOWN
        }

    fun start(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        loadHome(app)
        job = TunnelManager.scope.launch {
            val lite = LiteSettings(app)
            val settings = SettingsStore(app)
            var badSince = 0L
            var lastDown: Double? = null
            var lastDownChangeAt = 0L
            var lastTick = 0L
            var idle = false // «Авто» выключен или туннель не нужен
            while (isActive) {
                // 2.2.22: экран выключен — раз в 5 с, а не каждую секунду.
                val tickMs = if (!TunnelManager.statsSlow) 1_000L else if (idle) 30_000L else 5_000L
                delay(tickMs)
                // Монотонное время: оно не прыгает при смене часов. Если между тиками
                // прошло много (система заморозила приложение), всё, что было до этого,
                // не в счёт — иначе после разморозки «15 с без ответа» наступают мгновенно
                // и профиль переключается, хотя он ни при чём (журнал 09.12, 04:32).
                val now = android.os.SystemClock.elapsedRealtime()
                val frozen = lastTick > 0L && now - lastTick > FROZEN_GAP_MS + tickMs - 1_000L
                lastTick = now
                val wanted = TunnelManager.running.value || TunnelManager.isConnecting.value ||
                    TunnelManager.isReconnecting.value
                idle = !wanted || !(lite.autoSwitch.first() || pingSwitchGroup(app, settings.currentProfileId.first()) != null)
                if (idle) {
                    badSince = 0L; lastDown = null; continue
                }
                if (frozen) {
                    badSince = 0L; lastDownChangeAt = now
                    settleUntil = maxOf(settleUntil, now + SETTLE_MS + 10_000)
                    continue
                }
                // Пауза из-за сети: профиль не виноват, ждём сеть. После неё — 30 с на
                // подтверждение сети и переподключение.
                if (TunnelManager.pausedForNetwork) {
                    badSince = 0L; settleUntil = now + 30_000; continue
                }
                val currentId = runCatching { settings.currentProfileId.first() }.getOrDefault("")
                // 2.2.39: идёт установка сервера — он перезапускается, профиль ни при чём.
                if (com.wdtt.client.servers.SshDeployer.progress.value.running) {
                    badSince = 0L; grace(); continue
                }
                maybeReturnHome(app, currentId)
                // Свой перезапуск (смена мощности, сети, повтор) — не поломка профиля:
                // после него даём 25 с на подъём (журнал 10.12, 00:12 — «Авто» сменил
                // профиль, пока пользователь двигал ползунок мощности).
                val restartAt = TunnelManager.lastRestartElapsedMs
                if (restartAt > 0L && now - restartAt < 25_000L) {
                    badSince = 0L; continue
                }
                val down = TunnelManager.trafficDownMb.value
                if (down != null && down != lastDown) { lastDown = down; lastDownChangeAt = now }
                // Экран выключен — статистика раз в 30 с, окно шире.
                val answering = TunnelManager.pingMs.value > 0 ||
                    now - lastDownChangeAt < (if (TunnelManager.statsSlow) 75_000L else 10_000L)
                val healthy = TunnelManager.running.value && !TunnelManager.isConnecting.value &&
                    TunnelManager.linkProblem.value == null && TunnelManager.activeWorkers.value > 0 && answering
                val sn = switchNowFor
                if (sn != null) {
                    switchNowFor = null
                    if (sn == currentId && !healthy) badSince = now - BAD_FOR_MS
                }
                if (healthy || now < settleUntil) { if (healthy) badSince = 0L; continue }
                // Нет интернета или сбой DNS — профиль ни при чём.
                if (now < holdUntil) { badSince = 0L; continue }
                if (badSince == 0L) { badSince = now; continue }
                if (now - badSince < BAD_FOR_MS) continue
                // Проверка сервера ещё идёт — ждём её вывода, не переключаем вслепую.
                if (now < checkPendingUntil) continue

                // 2.2.27: без интернета профиль не меняем — новый запуск не найдёт DNS и
                // туннель остановится совсем (журнал 23.12, 16:57).
                if (!InternetCheck.direct()) {
                    holdUntil = android.os.SystemClock.elapsedRealtime() + NO_NET_HOLD_MS
                    TunnelManager.addNetworkLog("[АВТО] Интернета нет — профиль не переключаю")
                    badSince = 0L; continue
                }
                val inSub = runCatching { fastestInSubscription(app, currentId) }.getOrNull()
                val next = inSub ?: (if (lite.autoSwitch.first()) nextProfile(app) else null) ?: run {
                    badSince = 0L
                    // Никто не ответил — не гонять замеры каждые 15 секунд.
                    holdUntil = android.os.SystemClock.elapsedRealtime() + NO_NET_HOLD_MS
                    continue
                }
                if (settings.currentProfileId.first() != currentId) { badSince = 0L; continue }
                TunnelManager.addNetworkLog("[АВТО] Профиль не работает ${BAD_FOR_MS / 1000} с — переключаюсь на «${next.second}»")
                // Смена ключа внутри подписки — не уход с основного профиля.
                if (inSub == null && currentId.isNotBlank()) {
                    synchronized(home) { home.onAutoSwitch(currentId, next.first, System.currentTimeMillis()) }
                    saveHome(app)
                }
                ProfilesStore(app).applyProfile(app, next.first)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { TunnelControl.restart(app) }
                badSince = 0L; lastDown = null
            }
        }
    }

    /**
     * Ушли с основного профиля — раз в несколько минут проверяем его напрямую и,
     * как только он отвечает, возвращаемся (журнал 11.12: после 17:34 OBS
     * остался на запасном сервере и сам не вернулся).
     */
    /** 2.2.39: туннель перезапускается — даём ему подняться (и после ручного перезапуска). */
    fun grace() {
        settleUntil = android.os.SystemClock.elapsedRealtime() + SETTLE_MS + 10_000
    }

    private fun maybeReturnHome(app: Context, currentId: String) {
        if (homeCheckRunning) return
        val wall = System.currentTimeMillis()
        val due: Boolean
        val homeId: String?
        synchronized(home) {
            val before = home.homeId
            due = home.tick(currentId, wall)
            homeId = home.homeId
            if (before != homeId) saveHome(app)
            if (due) home.onCheckStarted(wall)
        }
        if (!due || homeId == null) return
        saveHome(app)
        homeCheckRunning = true
        TunnelManager.scope.launch {
            try {
                val profile = ProfilesStore(app).profiles.first().firstOrNull { it.id == homeId }
                if (profile == null) {
                    synchronized(home) { home.reset() }
                    saveHome(app)
                    return@launch
                }
                if (profile.peer.isBlank()) return@launch
                if (ProfileStatusClient.directReach(profile.peer) != ProfileStatusClient.DirectReach.OK) return@launch
                val stillAway = runCatching { SettingsStore(app).currentProfileId.first() }.getOrDefault("")
                if (stillAway == homeId || TunnelManager.pausedForNetwork) return@launch
                val name = profile.name.ifBlank { "Профиль" }
                TunnelManager.addNetworkLog("[АВТО] Основной профиль «$name» снова отвечает — возвращаюсь на него")
                synchronized(home) { home.onReturn(System.currentTimeMillis()) }
                saveHome(app)
                ProfilesStore(app).applyProfile(app, homeId)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { TunnelControl.restart(app) }
            } catch (_: Exception) {
            } finally {
                homeCheckRunning = false
            }
        }
    }

    private const val HOME_PREFS = "obs_auto_home"

    private fun loadHome(app: Context) {
        val p = app.getSharedPreferences(HOME_PREFS, Context.MODE_PRIVATE)
        synchronized(home) {
            home.homeId = p.getString("home", null)
            home.awayId = p.getString("away", null)
            home.backoffMs = p.getLong("backoff", HomeReturn.BASE_MS)
            home.nextCheckAt = p.getLong("next", 0L)
            home.returnedAt = p.getLong("returned", 0L)
        }
    }

    private fun saveHome(app: Context) {
        val p = app.getSharedPreferences(HOME_PREFS, Context.MODE_PRIVATE)
        synchronized(home) {
            p.edit()
                .putString("home", home.homeId)
                .putString("away", home.awayId)
                .putLong("backoff", home.backoffMs)
                .putLong("next", home.nextCheckAt)
                .putLong("returned", home.returnedAt)
                .apply()
        }
    }

    /** The profile after the active one in the user's order (wraps around); id and name. */
    /** Группа подписки, где включено переключение по пингу и есть из чего выбирать. */
    private suspend fun pingSwitchGroup(context: Context, currentId: String): String? {
        val store = ProfilesStore(context)
        val groupId = store.getProfileOnce(currentId)?.groupId?.takeIf { it.isNotBlank() } ?: return null
        return groupId.takeIf { g -> store.subscriptions.first().any { it.groupId == g && it.pingSwitch } }
    }

    /** Самый быстрый ответивший ключ той же подписки; null — не подписка или никто не ответил. */
    private suspend fun fastestInSubscription(context: Context, currentId: String): Pair<String, String>? {
        val groupId = pingSwitchGroup(context, currentId) ?: return null
        val others = ProfilesStore(context).profiles.first().filter { it.groupId == groupId && it.id != currentId }
        if (others.isEmpty()) return null
        val pings = ProfilePing.measureAll(context, others) { _, _ -> }
        val best = others.filter { (pings[it.id] ?: -1L) > 0 }.minByOrNull { pings.getValue(it.id)!! } ?: return null
        return best.id to best.name.ifBlank { "Ключ" }
    }

    private suspend fun nextProfile(context: Context): Pair<String, String>? {
        val current = SettingsStore(context).currentProfileId.first()
        // На WARP переходят только вручную (решение 28.12).
        val all = ProfilesStore(context).profiles.first().filter { !it.isWarp || it.id == current }
        if (all.size < 2) return null
        val i = all.indexOfFirst { it.id == current }
        val next = all[(i + 1).mod(all.size)]
        return next.id to next.name.ifBlank { "Профиль" }
    }
}
