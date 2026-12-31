package main

import (
	"errors"
	"bufio"
	"context"
	"flag"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

// CaptchaResultChan — канал для получения токена капчи из внешнего решателя (WebView)
var CaptchaResultChan = make(chan string, 1)

var captchaModeValue atomic.Value

func init() {
	captchaModeValue.Store("auto")
}

func normalizeCaptchaMode(mode string) string {
	switch strings.ToLower(strings.TrimSpace(mode)) {
	case "auto", "rjs", "wv":
		return strings.ToLower(strings.TrimSpace(mode))
	default:
		return "auto"
	}
}

func setCaptchaMode(mode string) string {
	normalized := normalizeCaptchaMode(mode)
	captchaModeValue.Store(normalized)
	return normalized
}

func getCaptchaMode() string {
	mode, _ := captchaModeValue.Load().(string)
	if mode == "" {
		return "auto"
	}
	return mode
}

// drainCaptchaResult удаляет устаревший результат капчи из канала
func drainCaptchaResult() {
	select {
	case <-CaptchaResultChan:
	default:
	}
}

func runHashChecks(ctx context.Context, hashes []string) {
	log.Printf("[CHECK] Проверка VK-хешей: %d", len(hashes))
	for i, hash := range hashes {
		fmt.Printf("HASH_CHECK_START|%d|%s\n", i+1, hash)
		checkCtx, cancel := context.WithTimeout(ctx, 90*time.Second)
		_, _, turnURLs, err := GetCreds(checkCtx, hash, 9000+i)
		cancel()

		status, message := classifyHashCheckError(err)
		if err == nil {
			status = "ok"
			message = fmt.Sprintf("TURN urls=%d", len(turnURLs))
		}
		fmt.Printf("HASH_CHECK|%d|%s|%s|%s\n", i+1, hash, status, sanitizeHashCheckMessage(message))
	}
}

func classifyHashCheckError(err error) (string, string) {
	if err == nil {
		return "ok", ""
	}
	text := strings.ToLower(err.Error())
	switch {
	case strings.Contains(text, "captcha_required") || strings.Contains(text, "captcha_wait_required"):
		return "captcha", "VK просит капчу"
	case strings.Contains(text, "call not found") ||
		strings.Contains(text, "joinconversationbylink") ||
		strings.Contains(text, "missing turn_server") ||
		strings.Contains(text, "9000") ||
		strings.Contains(text, "callunavailable"):
		return "dead", "Звонок не найден или закрыт"
	case strings.Contains(text, "flood") || strings.Contains(text, "rate limit") || strings.Contains(text, "error_code:29"):
		return "limited", "VK временно ограничил запросы"
	case strings.Contains(text, "timeout") || strings.Contains(text, "deadline") || strings.Contains(text, "lookup") || strings.Contains(text, "network"):
		return "network", "Сетевая ошибка"
	default:
		return "error", err.Error()
	}
}

func sanitizeHashCheckMessage(message string) string {
	message = strings.ReplaceAll(message, "\n", " ")
	message = strings.ReplaceAll(message, "\r", " ")
	message = strings.ReplaceAll(message, "|", "/")
	if len(message) > 180 {
		return message[:180]
	}
	return message
}

// applyLocalTimeZone — время журнала как на телефоне. Go на Android не знает
// часовой пояс системы и пишет UTC, а приложение — местное время: строки
// журнала расходились на несколько часов. Приложение передаёт смещение.
func applyLocalTimeZone() {
	v := strings.TrimSpace(os.Getenv("OBS_TZ_OFFSET"))
	if v == "" {
		return
	}
	sec, err := strconv.Atoi(v)
	if err != nil || sec < -14*3600 || sec > 14*3600 {
		return
	}
	time.Local = time.FixedZone("local", sec)
}

func main() {
	applyLocalTimeZone()
	log.SetFlags(log.Ldate | log.Ltime | log.Lmicroseconds)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	// After STOP the process must go away promptly. In RAW mode the dispatcher
	// waits for a read on the TUN fd that a cancel does not interrupt; without
	// this the app had to kill the process.
	// 2.1.6: 1 с вместо 3: приложение ждёт клиента ~2,7 с и при 162 потоках
	// не дожидалось (журнал 10.12, 00:26 и 00:31 — «клиент не завершился»).
	go func() {
		<-ctx.Done()
		time.Sleep(time.Second)
		log.Println("[КЛИЕНТ] Остановка затянулась — выхожу принудительно")
		os.Exit(0)
	}()

	// Сигналы
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGINT)
	// Приложение перестаёт читать stdout раньше, чем клиент выходит: без этого
	// запись в закрытый pipe убивала процесс SIGPIPE (код 141 в журнале).
	signal.Ignore(syscall.SIGPIPE)
	go func() {
		select {
		case s := <-sig:
			log.Printf("[КЛИЕНТ] Сигнал %v, завершаю...", s)
			cancel()
		case <-ctx.Done():
			return
		}
		select {
		case s := <-sig:
			log.Printf("[КЛИЕНТ] Повторный %v, принудительный выход", s)
			os.Exit(1)
		case <-ctx.Done():
		}
	}()

	var pauseFlag int32

	// STDIN для PAUSE/RESUME/STOP и CAPTCHA_RESULT
	go func() {
		scanner := bufio.NewScanner(os.Stdin)
		for scanner.Scan() {
			line := strings.TrimSpace(scanner.Text())
			if !strings.Contains(line, "error:tunnel stopped") && !strings.HasPrefix(line, "GROUPS ") {
				log.Printf("[STDIN] %s", line)
			}
			switch {
			case line == "PAUSE":
				atomic.StoreInt32(&pauseFlag, 1)
			case line == "RESUME":
				atomic.StoreInt32(&pauseFlag, 0)
			case line == "SCREEN_OFF":
				// Экран выключен: реже keepalive, чтобы радио спало (liveness.go).
				lowPowerMode.Store(true)
			case line == "SCREEN_ON":
				lowPowerMode.Store(false)
			case line == "WHITELIST_ON":
				setWhitelistMode(true)
			case line == "WHITELIST_OFF":
				setWhitelistMode(false)
			case line == "NET_CHANGE":
				netChangeAt.Store(time.Now().UnixNano())
			case line == "CELL_CHANGE":
				// 2.2.21: телефон перешёл на другую соту — проверяем потоки сразу.
				if triggerFastCheck(time.Now()) {
					log.Printf("[СЕТЬ] Смена соты — проверяю потоки сразу, мёртвые переподключаю через %d с", int(fastDeathTimeout.Seconds()))
				}
			case strings.HasPrefix(line, "NET_INFO "):
				setNetInfo(strings.TrimPrefix(line, "NET_INFO "))
			case strings.HasPrefix(line, "NET_TYPE "):
				setNetType(strings.TrimPrefix(line, "NET_TYPE "))
			case strings.HasPrefix(line, "GROUPS "):
				n, err := strconv.Atoi(strings.TrimPrefix(line, "GROUPS "))
				// Напрямую потоки VK трафик не везут — лишние группы не будим.
				if routeDirect.Load() {
					n = 1
				}
				if err == nil && n >= 0 && idleKeepWorkers.Load() > 0 && idlePark.limitTo(n) {
					active := idlePark.activeWorkers()
					health.setTotal(active)
					log.Printf("[АВТО] По нагрузке работают %d из %d потоков (без перезапуска)", active, idleAllWorkers.Load())
				}
			case line == "TUN_SWAP":
				select {
				case tunSwapCh <- struct{}{}:
				default:
				}
			case line == "IDLE_ON":
				all, keep := int(idleAllWorkers.Load()), int(idleKeepWorkers.Load())
				if all > keep && keep > 0 && idlePark.limitTo(1) {
					health.setTotal(keep)
					log.Printf("[ЭКОНОМИЯ] Простой: усыпляю %d потоков, работают %d из %d (без перезапуска)", all-keep, keep, all)
				}
			case line == "IDLE_OFF":
				if idlePark.limitTo(0) {
					all := int(idleAllWorkers.Load())
					health.setTotal(all)
					log.Printf("[ЭКОНОМИЯ] Бужу усыплённые потоки — снова %d", all)
				}
			case line == "STOP":
				cancel()
				return
			case strings.HasPrefix(line, "CAPTCHA_RESULT|"):
				result := strings.TrimPrefix(line, "CAPTCHA_RESULT|")
				drainCaptchaResult()
				CaptchaResultChan <- result
				log.Printf("[КАПЧА] Результат от Kotlin записан в канал")
			case strings.HasPrefix(line, "TURN_CREDS|"):
				handleTurnCredsStdinLine(line)
			}
		}
	}()

	host := flag.String("turn", "", "свои TURN-адреса вместо адресов VK: IP или IP:порт через запятую")
	port := flag.String("port", "", "переопределить порт TURN")
	listen := flag.String("listen", "127.0.0.1:9000", "локальный адрес")
	flag.StringVar(&olcSocks, "olc-socks", "", "канал МТС Линк: SOCKS5 olcRTC, host:port")
	flag.IntVar(&olcBridge, "olc-bridge", 56010, "канал МТС Линк: порт моста на сервере")
	vkHash := flag.String("vk", "", "хеши VK-звонков (через запятую)")
	peerAddr := flag.String("peer", "", "адрес:порт VPS сервера")
	numW := flag.Int("n", 9, "количество воркеров")
	pingOnly := flag.Bool("ping-only", false, "запустить только замер задержки и выйти")

	deviceID := flag.String("device-id", "unknown", "уникальный ID устройства")
	deviceName := flag.String("device-name", "", "модель устройства для владельца сервера")
	netTypeFlag := flag.String("net-type", "", "тип сети телефона для статистики: cell, wifi, other")
	netInfoFlag := flag.String("net-info", "", "оператор и белые списки для карточки устройства: op=...&wl=yes|no")
	netHandle := flag.Uint64("net-handle", 0, "handle сети Android, к которой привязать сокеты (Wi‑Fi без интернета → мобильная); 0 — сеть по умолчанию")
	connPassword := flag.String("password", "", "пароль подключения")
	captchaMode := flag.String("captcha-mode", "auto", "режим обхода капчи (auto/wv/rjs)")
	vkAuthMode := flag.String("vk-auth", "anonymous", "режим VK авторизации (account/anonymous)")
	vkAnonPath := flag.String("vk-anon-path", "vkcalls", "анонимный путь VK TURN (vkcalls/legacy)")
	vkCredsFile := flag.String("vk-creds-file", "", "файл с TURN кредами от аккаунта VK")
	goDNS := flag.String("go-dns", "yandex", "DNS для VK (yandex/cloudflare/google, doh-yandex/doh-cloudflare/doh-google, custom:IP или doh:URL)")
	dnsFallback := flag.String("dns-fallback", "", "DNS текущей сети (оператора/роутера) через запятую — запасной для -go-dns, основной для -go-dns operator")
	obfsMode := flag.String("obfs", "audio", "режим обфускации (audio/video/unified)")
	checkHashes := flag.Bool("check-hashes", false, "проверить VK-хеши и выйти")
	connMode := flag.String("mode", "vpn", "режим клиента (vpn|socks|rawtun)")
	socksAddr := flag.String("socks", "127.0.0.1:1080", "локальный SOCKS5 (только -mode socks)")
	socksAuth := flag.Bool("socks-auth", false, "требовать логин и пароль SOCKS5")
	socksUser := flag.String("socks-user", "", "логин SOCKS5")
	socksPass := flag.String("socks-pass", "", "пароль SOCKS5")
	noDTLS := flag.Bool("notls", false, "прямой режим: RTP-obfs AEAD без DTLS поверх TURN (нужен сервер с -listen-direct)")
	turnTCP := flag.Bool("turn-tcp", false, "то же, что -turn-transport tcp (оставлено для совместимости)")
	flag.BoolVar(&turnSplitEnabled, "turn-split", false, "эксперимент: дробить первый запрос к TURN по TCP")
	turnTransport := flag.String("turn-transport", "", "транспорт до TURN-relay VK: udp, tcp или mixed (по умолчанию udp, или tcp при -turn-tcp)")
	apiProxy := flag.String("api-proxy", "", "rawtun: локальный адрес 127.0.0.1:порт для запросов приложения к API сервера через туннель")
	releaseProxy := flag.String("release-proxy", "", "rawtun: локальный HTTP-прокси 127.0.0.1:порт для проверки обновлений приложения через туннель (только релизы GitHub)")
	apiTarget := flag.String("api-target", "", "rawtun: адрес HTTP API сервера ip:порт (цель прокси API)")
	apiKey := flag.String("api-key", "", "rawtun: ключ входа в прокси API (заголовок X-Obs-Key); без него чужие приложения получают 403")
	proxyBridge := flag.Bool("proxy-bridge", false, "с -proxy-link: ключ подключается к своему серверу через туннель WDTT (мост VLESS↔WDTT)")
	warpPing := flag.Bool("warp-ping", false, "с -proxy-link warp://: измерить пинг WARP и выйти")
	warpTurnProbeFlag := flag.Bool("warp-turn-probe", false, "с -proxy-link warp://: опыт WARP через relay VK Teams и выйти")
	proxyLink := flag.String("proxy-link", "", "ключ vless:// vmess:// trojan:// ss:// — работа через Xray вместо VK (TUN fd как в -mode rawtun)")
	tunFdSock := flag.String("tun-fd-sock", "", "unix-сокет для получения TUN fd от Android (только -mode rawtun)")
	diagOnly := flag.Bool("diag", false, "проверить соединение через VK (TURN, сервер, пароль, порты, MTU) и выйти")
	diagKeyToken := flag.String("diag-key", "", "ключ диагностики сервера из ссылки (dk=)")
	diagPortsFlag := flag.String("diag-ports", "", "порты сервера для проверки: dtls=56000,direct=56002,raw=56003")
	diagAuto := flag.Bool("diag-auto", true, "проверять соединение автоматически, если туннель не поднимается")
	diagTrigger := flag.String("diag-trigger", "", "файл-триггер: появился — запустить проверку (для приложения)")

	flag.Parse()
	apiProxyKey = *apiKey
	if *netHandle != 0 {
		boundNetHandle.Store(*netHandle)
		log.Printf("[СЕТЬ] Сокеты клиента привязаны к мобильной сети (Wi‑Fi без интернета)")
	}
	deviceNameHint = *deviceName
	setNetType(*netTypeFlag)
	setNetInfo(*netInfoFlag)
	activeConnMode := strings.ToLower(strings.TrimSpace(*connMode))
	if activeConnMode != "socks" && activeConnMode != "rawtun" {
		activeConnMode = "vpn"
	}
	wgConfRefresh = activeConnMode == "vpn"
	if activeConnMode == "socks" && *socksAuth {
		if *socksUser == "" || *socksPass == "" {
			log.Fatal("[SOCKS] Для авторизации нужны логин и пароль")
		}
		if len([]byte(*socksUser)) > 255 || len([]byte(*socksPass)) > 255 {
			log.Fatal("[SOCKS] Логин и пароль должны быть не длиннее 255 байт")
		}
	}
	setupGlobalResolver(*goDNS, parseDNSFallback(*dnsFallback))
	// 2.2.66: проверка пинга WARP — до ветки -proxy-link. Раньше она стояла после неё, и с
	// -proxy-link warp:// клиент запускал обычное подключение WARP и ждал VPN-интерфейс:
	// «Проверить пинг профилей» для WARP всегда давал «нет ответа» (с 2.2.62).
	if *warpTurnProbeFlag {
		probeCtx, stop := context.WithTimeout(ctx, 80*time.Second)
		warpTurnProbe(probeCtx, *proxyLink)
		stop()
		return
	}
	if *warpPing {
		pingCtx, stop := context.WithTimeout(ctx, 35*time.Second) // 2.2.69: 20 с не хватало, когда порт 2408 молчит
		ms, err := warpProbe(pingCtx, *proxyLink)
		stop()
		if err != nil {
			log.Printf("[WARP] Ошибка профиля: %v", err)
		}
		fmt.Printf("WARP_PING %d\n", ms)
		return
	}
	if strings.TrimSpace(*proxyLink) != "" {
		if !*proxyBridge {
			if isWarpLink(*proxyLink) {
				runWarpMode(ctx, *proxyLink, *tunFdSock)
			} else {
				runProxyMode(ctx, *proxyLink, *tunFdSock)
			}
			workerErrors.flushAll()
			log.Println("[КЛИЕНТ] Все воркеры завершены")
			return
		}
		// Bridge VLESS↔WDTT: WDTT runs as in SOCKS mode (userspace WireGuard over
		// VK TURN) on a free local port; Xray dials the key's server through it.
		port, err := freeLocalPort()
		if err != nil {
			log.Fatalf("[PROXY] Мост: нет свободного порта: %v", err)
		}
		*socksAddr = fmt.Sprintf("127.0.0.1:%d", port)
		// 2.2.63: мост тоже под случайным паролем — иначе любое приложение выходило бы через туннель.
		*socksAuth = true
		*socksUser, *socksPass = localSocksAuth.user, localSocksAuth.pass
		activeConnMode = "socks"
		wgConfRefresh = false
		go runProxyMode(ctx, *proxyLink, *tunFdSock, *socksAddr)
	}
	activeCaptchaMode := setCaptchaMode(*captchaMode)
	activeVkAuthMode := setVkAuthMode(*vkAuthMode)
	activeVkAnonPath := setVkAnonPath(*vkAnonPath)


	if err := loadVkCredsFile(*vkCredsFile); err != nil {
		log.Fatalf("[КЛИЕНТ] Ошибка чтения vk-creds-file: %v", err)
	}

	// В режиме VK Teams хеш звонка не нужен (движок создаёт свой звонок): если
	// хеш не задан, подставляем плейсхолдер — он лишь различает группы потоков.
	if activeVkAuthMode == vkAuthModeTeams && strings.TrimSpace(*vkHash) == "" {
		*vkHash = teamsHashPlaceholder
	}

	hashes := ParseHashes(*vkHash)
	if *checkHashes {
		if len(hashes) == 0 {
			log.Fatal("[CHECK] Нужен -vk со списком хешей")
		}
		log.Printf("[КЛИЕНТ] VK auth mode: %s (hash-check)", activeVkAuthMode)
		if activeVkAuthMode == "anonymous" {
			log.Printf("[КЛИЕНТ] VK anon path: %s", activeVkAnonPath)
		}
		log.Printf("[КЛИЕНТ] Captcha mode: %s", activeCaptchaMode)
		runHashChecks(ctx, hashes)
		return
	}

	log.Printf("[КЛИЕНТ] VK auth mode: %s", activeVkAuthMode)
	if activeVkAuthMode == "anonymous" {
		log.Printf("[КЛИЕНТ] VK anon path: %s", activeVkAnonPath)
	}

	if *peerAddr == "" || *vkHash == "" {
		log.Fatal("[КЛИЕНТ] Нужны -peer и -vk")
	}

	peer, err := net.ResolveUDPAddr("udp", *peerAddr)
	// 2.2.22: после смены сети DNS может отвечать не сразу — ищем адрес сервера
	// до 60 с, а не падаем через 20 с (журнал 17.12 18:08).
	for deadline := time.Now().Add(60 * time.Second); err != nil && isDNSError(err) && time.Now().Before(deadline); {
		log.Printf("[КЛИЕНТ] Адрес сервера не найден (%v), повтор через 3 с", err)
		select {
		case <-ctx.Done():
			return
		case <-time.After(3 * time.Second):
		}
		peer, err = net.ResolveUDPAddr("udp", *peerAddr)
	}
	if err != nil {
		log.Fatalf("[КЛИЕНТ] Ошибка разбора пира: %v", err)
	}

	if len(hashes) == 0 {
		log.Fatal("[КЛИЕНТ] Нет хешей VK")
	}

	if *connPassword == "" {
		log.Fatal("[КЛИЕНТ] Нужен -password: WRAP ключ теперь выводится из пароля подключения")
	}

	// WRAP key
	wrapKey, err := deriveWrapKey(*connPassword)
	if err != nil {
		log.Fatalf("[КЛИЕНТ] WRAP key derive: %v", err)
	}

	// Лимит воркеров: 27 на хеш × 6 хешей (SettingsStore.MAX_TOTAL_WORKERS).
	maxWorkers := 162
	if *numW > maxWorkers {
		*numW = maxWorkers
	}
	if getVkAuthMode() == "account" {
		const accountMaxWorkers = 4
		if *numW > accountMaxWorkers {
			log.Printf("[КЛИЕНТ] Аккаунт VK: TURN-квота ~%d relay на сессию, потоков %d -> %d", accountMaxWorkers, *numW, accountMaxWorkers)
			*numW = accountMaxWorkers
		}
		if *numW < 1 {
			*numW = 1
		}
	} else {
		if *numW < workersPerGroup {
			*numW = workersPerGroup
		}
		*numW = (*numW / workersPerGroup) * workersPerGroup
	}

	activeTurnTransport := normalizeTurnTransport(*turnTransport)
	if strings.TrimSpace(*turnTransport) == "" && *turnTCP {
		activeTurnTransport = turnTransportTCP
	}

	tp := &TurnParams{
		Hosts:     parseTurnHosts(*host),
		Port:      *port,
		Hashes:    hashes,
		WrapKey:   wrapKey,
		ObfsMode:  normalizeObfsMode(*obfsMode),
		NoDTLS:    *noDTLS,
		RawMode:   activeConnMode == "rawtun",
		Transport: activeTurnTransport,
	}

	diagCfg := &diagConfig{
		TP:       tp,
		Peer:     peer,
		Listener: diagTargetListener(tp),
		Ports:    parseDiagPorts(*diagPortsFlag),
		Password: *connPassword,
		DeviceID: *deviceID,
	}
	if secret, err := parseDiagToken(*diagKeyToken); err != nil {
		log.Printf("[ДИАГ] %v — проверка будет без ключа сервера", err)
	} else if secret != nil {
		if key, err := deriveDiagKey(secret); err == nil {
			diagCfg.DiagKey = key
		}
	}
	diagHash := hashes[0]
	diagCfg.Creds = func(ctx context.Context, fresh bool) (*Credentials, error) {
		// Обычно — креды первой группы из кэша (без лишнего запроса к VK);
		// fresh — отдельный поток, если квоту на них уже выбрали воркеры.
		stream := 100
		if fresh {
			stream = 990
			getStreamCache(stream).invalidate(stream)
		}
		u, p, urls, err := GetCreds(ctx, diagHash, stream)
		if err != nil {
			return nil, err
		}
		return &Credentials{User: u, Pass: p, TurnURLs: urls, CacheStreamID: stream}, nil
	}

	if *diagOnly {
		v := runDiagnostics(ctx, diagCfg, "manual")
		if v.Sev == "error" {
			os.Exit(2)
		}
		return
	}

	if *pingOnly {
		var lastErr error
		for i, hash := range hashes {
			user, pass, turnURLs, err := GetCreds(ctx, hash, 999)
			if err != nil {
				lastErr = fmt.Errorf("GetCreds hash %d: %v", i, err)
				continue
			}
			creds := &Credentials{User: user, Pass: pass, TurnURLs: turnURLs, CacheStreamID: 999}
			rtt, err := RunPing(ctx, tp, peer, creds)
			if err != nil {
				lastErr = fmt.Errorf("RunPing hash %d: %v", i, err)
				continue
			}
			fmt.Printf("PING_RESULT|%d\n", rtt)
			os.Exit(0)
		}
		// Если все хеши провалились
		fmt.Printf("PING_ERROR|All hashes failed. Last error: %v\n", lastErr)
		os.Exit(1)
	}

	// Слушаем локально (SO_REUSEADDR — быстрый перезапуск без «address already in use»)
	localConn, err := listenUDP(*listen)
	if err != nil {
		log.Fatalf("[КЛИЕНТ] Ошибка слушателя %s: %v", *listen, err)
	}
	if uc, ok := localConn.(*net.UDPConn); ok {
		_ = uc.SetReadBuffer(socketBufSize)
		_ = uc.SetWriteBuffer(socketBufSize)
	}
	stopLocalConn := context.AfterFunc(ctx, func() { _ = localConn.Close() })
	defer stopLocalConn()

	_, localPort, _ := net.SplitHostPort(*listen)
	if localPort == "" {
		localPort = "9000"
	}

	numGroups := (*numW + workersPerGroup - 1) / workersPerGroup
	setTeamsGroupsPerCall(numGroups)

	wrapStatus := "OFF"
	if len(wrapKey) == wrapKeyLen {
		wrapStatus = "ON (password HKDF + RTP AEAD)"
	}

	captchaStatus := "AUTO: Go v2 x2 -> WBV Auto x2 -> Go v2 x1 -> Manual WBV"
	switch activeCaptchaMode {
	case "wv":
		captchaStatus = "WBV selected in Android"
	case "rjs":
		captchaStatus = "RJS Go v2 with WBV Auto fallback"
	}

	log.Println("[КЛИЕНТ] ═══════════════════════════════════════")
	log.Printf("[КЛИЕНТ] VK Creds: 2 stable app_id с циклическим fallback")
	log.Printf("[КЛИЕНТ] TLS: Chrome 146 fingerprint")
	log.Printf("[КЛИЕНТ] Воркеров: %d (групп: %d, по %d)", *numW, numGroups, workersPerGroup)
	if activeVkAuthMode == vkAuthModeTeams {
		log.Printf("[КЛИЕНТ] VK Teams: звонков %d (групп на звонок: %d)", (numGroups+teamsGroupsPerCall-1)/teamsGroupsPerCall, teamsGroupsPerCall)
	}
	health.setTotal(*numW)
	idleAllWorkers.Store(int32(*numW))
	if *numW > workersPerGroup {
		idleKeepWorkers.Store(workersPerGroup)
	}
	log.Printf("[КЛИЕНТ] Хешей: %d", len(hashes))
	log.Printf("[КЛИЕНТ] Слушаю: %s | Пир: %s", *listen, *peerAddr)
	if tp.Transport == turnTransportMixed {
		log.Printf("[КЛИЕНТ] TURN-транспорт: смешанный (TCP + UDP по очереди)")
	} else {
		log.Printf("[КЛИЕНТ] TURN-транспорт: %s", strings.ToUpper(tp.Transport))
	}
	if len(tp.Hosts) > 0 {
		log.Printf("[КЛИЕНТ] Свои TURN-адреса: %s", strings.Join(tp.Hosts, ", "))
	}
	log.Printf("[КЛИЕНТ] Режим: %s", activeConnMode)
	if activeConnMode == "socks" {
		log.Printf("[КЛИЕНТ] SOCKS5: %s", *socksAddr)
		if *socksAuth {
			log.Printf("[КЛИЕНТ] SOCKS5: авторизация по логину и паролю включена")
		}
	}
	log.Printf("[КЛИЕНТ] WRAP: %s", wrapStatus)
	log.Printf("[WRAP] Ключ выведен из пароля, режим RTP AEAD активен")
	log.Printf("[КЛИЕНТ] Device ID: %s", *deviceID)
	log.Printf("[КЛИЕНТ] Captcha: %s", captchaStatus)
	log.Println("[КЛИЕНТ] ═══════════════════════════════════════")

	stats := NewStats()
	shutdownCh := make(chan struct{})
	go func() {
		<-ctx.Done()
		close(shutdownCh)
	}()
	go stats.RunLoop(shutdownCh)
	diagCfg.TunnelReceiving = tunnelReceivingRecently
	go diagWatchdog(ctx, diagCfg, stats, &pauseFlag, *diagAuto, *diagTrigger)

	var disp *Dispatcher
	if activeConnMode == "rawtun" {
		rawModeActive.Store(true)
		go watchRawConfig(ctx)
	}
	if activeConnMode == "rawtun" {
		disp = NewDispatcherPendingTUN(ctx, stats)
	} else {
		disp = NewDispatcher(ctx, localConn, stats)
	}
	defer disp.Shutdown()

	configCh := make(chan string, 1)
	noMoreConfig := make(chan struct{}) // configCh не закрываем: в него пишут и прямые потоки
	configDone := make(chan struct{})
	go func() {
		defer close(configDone)
		select {
		case rawConf := <-configCh:
			if rawConf == "" {
				return
			}

			if strings.HasPrefix(rawConf, "RAWCONF:") {
				parts := strings.Split(strings.TrimPrefix(rawConf, "RAWCONF:"), "|")
				if len(parts) != 3 {
					log.Printf("[RAW] Некорректный RAWCONF: %q", rawConf)
					return
				}
				ip, dnsCSV, mtuStr := parts[0], parts[1], parts[2]
				fmt.Println()
				fmt.Println("╔══════════════ RAW Конфиг ══════════════╗")
				fmt.Printf("║ %-40s ║\n", fmt.Sprintf("IP = %s", ip))
				fmt.Printf("║ %-40s ║\n", fmt.Sprintf("DNS = %s", dnsCSV))
				fmt.Printf("║ %-40s ║\n", fmt.Sprintf("MTU = %s", mtuStr))
				fmt.Println("╚══════════════════════════════════════╝")

				if *tunFdSock == "" {
					log.Println("[RAW] Ошибка: -tun-fd-sock не указан")
					return
				}

				log.Println("[RAW] Ожидание TUN fd от Android...")
				var tunFile *os.File
				var fdErr error
				attempt := 0
				for {
					attempt++
					tunFile, fdErr = recvTunFD(*tunFdSock)
					if fdErr == nil {
						break
					}
					rawDiagf("recvTunFD попытка #%d неудачна: %v (повтор через 200мс)", attempt, fdErr)
					select {
					case <-ctx.Done():
						rawDiagf("recvTunFD: ctx отменён, прекращаю попытки")
						return
					case <-time.After(200 * time.Millisecond):
					}
				}
				rawDiagf("recvTunFD успешен на попытке #%d, fd=%v", attempt, tunFile.Fd())
				disp.AttachTUN(tunFile)
				log.Println("[RAW] TUN подключён, трафик пошёл")
				rawTunAttached.Store(true)
				go tunSwapLoop(ctx, disp, *tunFdSock)
				startAPIProxy(ctx, disp, ip, mtuStr, *apiProxy, *apiTarget, *releaseProxy)
				return
			}

			noteWgConfigDelivered(rawConf)
			finalConf := announceWgConfig(rawConf)

			if activeConnMode == "socks" {
				dev, tnet, err := startUserspaceWireGuard(finalConf)
				if err != nil {
					log.Printf("[SOCKS] Ошибка userspace WG: %v", err)
					return
				}
				defer dev.Close()
				if err := runSocks5Server(ctx, *socksAddr, tnet, *socksAuth, *socksUser, *socksPass); err != nil {
					log.Printf("[SOCKS] Сервер остановлен: %v", err)
				}
			}
		case <-noMoreConfig:
		case <-ctx.Done():
		}
	}()
	// 2.2.9: прямой маршрут до сервера, VK в запасе (direct_route.go).
	startDirectRoute(ctx, tp, peer, disp, *deviceID, *connPassword, stats, configCh)

	var wg sync.WaitGroup
	workerIDCounter := 1

	var prevWaitReady <-chan struct{}

	if olcMode() { // канал МТС Линк: потоки VK не поднимаем
		<-ctx.Done()
		numGroups = 0
	}

	for g := 0; g < numGroups; g++ {
		isFirst := (g == 0)

		var myWaitReady <-chan struct{}
		var mySignalReady chan<- struct{}

		if g > 0 {
			myWaitReady = prevWaitReady
		}
		if g < numGroups-1 {
			ch := make(chan struct{})
			mySignalReady = ch
			prevWaitReady = ch
		}

		startIdx := g * workersPerGroup
		endIdx := startIdx + workersPerGroup
		if endIdx > *numW {
			endIdx = *numW
		}
		groupSize := endIdx - startIdx
		if groupSize <= 0 {
			continue
		}

		ids := make([]int, groupSize)
		for i := range ids {
			ids[i] = workerIDCounter
			workerIDCounter++
		}

		gID := g + 1
		var cc chan<- string
		if isFirst {
			cc = configCh
		}

		wg.Add(1)
		go func(groupID int, isFirstGroup bool, configChan chan<- string, workerIds []int, startHashIndex int, waitR <-chan struct{}, sigR chan<- struct{}) {
			defer wg.Done()
			if isFirstGroup {
				WorkerGroup(ctx, groupID, startHashIndex, tp, peer, disp, localPort,
					isFirstGroup, configChan, workerIds, &pauseFlag, *deviceID, *connPassword, stats, waitR, sigR)
				return
			}
			// Группы после первой экономия может усыпить (IDLE_ON) и разбудить
			// (IDLE_OFF) — тогда группа запускается заново, без очереди групп.
			for {
				gctx, gcancel := context.WithCancel(context.WithValue(ctx, drainKey{}, idlePark.drainFlag(groupID)))
				if idlePark.register(groupID, gcancel) {
					WorkerGroup(gctx, groupID, startHashIndex, tp, peer, disp, localPort,
						false, nil, workerIds, &pauseFlag, *deviceID, *connPassword, stats, waitR, sigR)
					idlePark.unregister(groupID)
				}
				gcancel()
				waitR, sigR = nil, nil
				if ctx.Err() != nil || !idlePark.waitWake(ctx, groupID) {
					return
				}
				log.Printf("[ГРУППА #%d] Проснулась после простоя", groupID)
			}
		}(gID, isFirst, cc, ids, g, myWaitReady, mySignalReady)
	}

	wg.Wait()
	close(noMoreConfig)
	<-configDone
	workerErrors.flushAll()
	log.Println("[КЛИЕНТ] Все воркеры завершены")
}

// startAPIProxy поднимает стек api_tunnel.go для запросов приложения через
// туннель: к API сервера (listen → target) и к релизам GitHub (releaseListen,
// см. release_proxy.go). Ошибка здесь не влияет на сам туннель.
func startAPIProxy(ctx context.Context, disp *Dispatcher, ipStr, mtuStr, listen, target, releaseListen string) {
	api := listen != "" && target != ""
	if !api && releaseListen == "" {
		return
	}
	tunIP, err := netip.ParseAddr(strings.TrimSpace(strings.SplitN(ipStr, "/", 2)[0]))
	if err != nil {
		log.Printf("[API] Адрес туннеля не распознан (%q): %v", ipStr, err)
		return
	}
	var dst netip.AddrPort
	if api {
		if dst, err = resolveAPITarget(ctx, target); err != nil {
			log.Printf("[API] Адрес API сервера не распознан (%q): %v", target, err)
			api = false
		}
	}
	if !api && releaseListen == "" {
		return
	}
	mtu, _ := strconv.Atoi(strings.TrimSpace(mtuStr))
	t, err := newAPITunnel(ctx, tunIP, mtu, disp.injectUp)
	if err != nil {
		log.Printf("[API] Стек не создан: %v", err)
		return
	}
	disp.AttachAPI(t)
	var wg sync.WaitGroup
	if api {
		go netReporter(ctx, t.dial, dst) // 2.2.18: тип сети для статистики сервера
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := serveAPIProxy(ctx, listen, dst, t); err != nil {
				log.Printf("[API] Прокси остановлен: %v", err)
			}
		}()
	}
	if releaseListen != "" {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := serveReleaseProxy(ctx, releaseListen, t.dial); err != nil {
				log.Printf("[UPDATE] Прокси обновлений остановлен: %v", err)
			}
		}()
	}
	go func() {
		wg.Wait()
		t.close()
	}()
}

// resolveAPITarget принимает ip:порт или имя:порт (имя разрешается в IPv4).
func resolveAPITarget(ctx context.Context, target string) (netip.AddrPort, error) {
	if ap, err := netip.ParseAddrPort(target); err == nil && ap.Addr().Is4() {
		return ap, nil
	}
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return netip.AddrPort{}, err
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		return netip.AddrPort{}, err
	}
	addrs, err := net.DefaultResolver.LookupNetIP(ctx, "ip4", host)
	if err != nil || len(addrs) == 0 {
		return netip.AddrPort{}, fmt.Errorf("имя %s не разрешилось: %v", host, err)
	}
	return netip.AddrPortFrom(addrs[0].Unmap(), uint16(port)), nil
}

func isDNSError(err error) bool {
	var dnsErr *net.DNSError
	return errors.As(err, &dnsErr)
}
