package main

import (
	"context"
	"log"
	"math/rand"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const workersPerGroup = 9

const allocateGateInterval = 100 * time.Millisecond

// teamsFreshWindow — креды VK Teams моложе этого считаются уже свежими: их
// только что выпустила другая группа того же звонка.
const teamsFreshWindow = 20 * time.Second

// quotaRetryDelay — пауза после «Allocation Quota Reached» (486). Раньше
// было 30-60 с с первого же раза: при массовом переподключении (сервер
// вернулся, сменилась сеть) один поток, наткнувшийся на квоту, выпадал на
// полминуты, хотя слоты освобождаются за секунды. Теперь 2 → 4 → 8 → 16 →
// 30 с плюс разброс; со второго раза берутся свежие креды.
func quotaRetryDelay(streak int) time.Duration {
	if streak < 1 {
		streak = 1
	}
	d := 2 * time.Second
	for i := 1; i < streak && d < 30*time.Second; i++ {
		d *= 2
	}
	if d > 30*time.Second {
		d = 30 * time.Second
	}
	return d + time.Duration(rand.Intn(1000))*time.Millisecond
}

// workerRetryDelay — пауза перед повтором упавшего потока: 0,5 с с
// удвоением до 8 с плюс разброс, чтобы потоки не ломились разом. Раньше
// было 5-15 с на любую ошибку, и поток, споткнувшийся на старте, выпадал
// из набора на десяток секунд.
func workerRetryDelay(attempt int) time.Duration {
	if attempt < 1 {
		attempt = 1
	}
	d := 500 * time.Millisecond
	for i := 1; i < attempt && d < 8*time.Second; i++ {
		d *= 2
	}
	if d > 8*time.Second {
		d = 8 * time.Second
	}
	return d + time.Duration(rand.Intn(500))*time.Millisecond
}

// WorkerGroup:
// Запускает 9 потоков с одними кредами. Ротации нет — работает до смерти воркеров.
func WorkerGroup(
	ctx context.Context,
	groupID int,
	hashIndex int,
	tp *TurnParams,
	peer *net.UDPAddr,
	d *Dispatcher,
	localPort string,
	getConfig bool,
	configCh chan<- string,
	workerIDs []int,
	pauseFlag *int32,
	deviceID, password string,
	stats *Stats,
	waitReady <-chan struct{},
	signalReady chan<- struct{},
) {
	// Каскадный запуск: ждем свою очередь
	if waitReady != nil {
		log.Printf("[ГРУППА #%d] Ожидание сигнала от предыдущей группы...", groupID)
		select {
		case <-waitReady:
		case <-ctx.Done():
			return
		}
	}

	var configSent int32
	if !getConfig {
		configSent = 1
	}

	// Doze-mode пауза
	for atomic.LoadInt32(pauseFlag) != 0 {
		if ctx.Err() != nil {
			return
		}
		time.Sleep(1 * time.Second)
	}

	// A dead call (VK 951 «Call not found») must not stop the whole tunnel: the
	// group takes the next live call, and if none gives creds it still passes the
	// turn on, so the groups after it start.
	credStreamID := groupID * 100
	var creds *Credentials
	hash := ""
	var err error
	for k := 0; k < len(tp.Hashes); k++ {
		h := tp.Hashes[(hashIndex+k)%len(tp.Hashes)]
		if isDeadHash(h) {
			continue
		}
		short := h
		if len(short) > 8 {
			short = short[:8]
		}
		log.Printf("[ГРУППА #%d] Запрос кредов (хеш: %s...)", groupID, short)
		var user, pass string
		var turnURLs []string
		user, pass, turnURLs, err = GetCreds(ctx, h, credStreamID)
		if err == nil {
			hash = h
			creds = &Credentials{User: user, Pass: pass, TurnURLs: turnURLs, CacheStreamID: credStreamID}
			break
		}
		log.Printf("[ГРУППА #%d] Ошибка кредов: %v", groupID, err)
		if ctx.Err() != nil {
			return
		}
		if strings.Contains(err.Error(), "951") || strings.Contains(strings.ToLower(err.Error()), "call not found") {
			markDeadHash(h)
			log.Printf("[ГРУППА #%d] Звонок %s... не существует, пробую следующий", groupID, short)
			continue
		}
		break
	}
	if creds == nil {
		markDiagCredsFailed()
		if signalReady != nil {
			close(signalReady)
			log.Printf("[ГРУППА #%d] Креды не получены, очередь передана следующей группе", groupID)
		}
		return
	}

	log.Printf("[ГРУППА #%d] Креды OK, TURN: %v, %d воркеров", groupID, creds.TurnURLs, len(workerIDs))
	markDiagCredsReady()

	var configRequestInFlight int32
	var wg sync.WaitGroup
	var credsMu sync.RWMutex
	var refreshMu sync.Mutex
	var lastCredRefresh atomic.Int64

	refreshCreds := func(reason string) bool {
		refreshMu.Lock()
		defer refreshMu.Unlock()

		now := time.Now().Unix()
		last := lastCredRefresh.Load()
		if last > 0 && now-last < 15 {
			log.Printf("[TURN] Креды уже обновлялись %d сек назад, ждём следующий retry (%s)", now-last, reason)
			return true
		}

		getStreamCache(credStreamID).invalidate(credStreamID)
		if getVkAuthMode() == "account" {
			invalidateInjectedTurnCreds(hash)
		}
		// 3.0.7: без сети звонок не бросаем — новый всё равно не создать, а этот ещё жив.
		if getVkAuthMode() == vkAuthModeTeams && routeAvailable() && teamsDropStale(hash, credStreamID, time.Now().Add(-teamsFreshWindow)) {
			log.Printf("[TURN] Группа #%d: старый звонок VK Teams брошен, беру новые креды (%s)", groupID, reason)
		}
		u, p, urls, refreshErr := GetCreds(ctx, hash, credStreamID)
		if refreshErr != nil {
			// Процесс останавливают — запрос оборвали мы сами, это не сбой.
			if ctx.Err() == nil {
				log.Printf("[TURN] Не удалось обновить креды после %s: %v", reason, refreshErr)
			}
			return false
		}

		credsMu.Lock()
		creds = &Credentials{User: u, Pass: p, TurnURLs: urls, CacheStreamID: credStreamID}
		credsMu.Unlock()
		lastCredRefresh.Store(time.Now().Unix())
		log.Printf("[TURN] Креды обновлены после %s, TURN urls=%d", reason, len(urls))
		return true
	}

	// Сигнализируем следующей группе, что мы успешно запустились (креды получены + фора)
	if signalReady != nil {
		go func() {
			delayMs := 500 + rand.Intn(250)
			time.Sleep(time.Duration(delayMs) * time.Millisecond)
			close(signalReady)
			log.Printf("[ГРУППА #%d] Успешный старт! Передача эстафеты следующей группе...", groupID)
		}()
	}

	// Общий rate-limit на TURN Allocate по всей группе: не более одной новой
	// аллокации за тик, независимо от того, сколько воркеров сейчас готовы
	// её выполнить (стартовый stagger — отдельная вещь, см. workerDelay ниже —
	// он размазывает старт горутин, но не сами ретраи Allocate внутри уже
	// запущенных). Без этого на нестабильной сети несколько воркеров всё
	// равно накладываются друг на друга и вместе выжигают VK-квоту (error
	// 486) быстрее, чем должны. См. RunSession(allocateGate) в session.go и
	// комментарий там про free-turn-proxy — тот же приём.
	allocateTicker := time.NewTicker(allocateGateInterval)
	defer allocateTicker.Stop()

	// Массовый обрыв (tunnel_health.go): креды группы обновляет один поток.
	var groupCredsEpoch atomic.Int64
	groupCredsEpoch.Store(credsEpoch.Load())

	for i, wid := range workerIDs {
		wg.Add(1)
		idx := i

		workerDelay := time.Duration(i) * 75 * time.Millisecond
		firstWave := i < firstWaveSize

		go func(wid int, delay time.Duration) {
			defer wg.Done()

			if delay > 0 {
				select {
				case <-time.After(delay):
				case <-ctx.Done():
					return
				}
			}

			shouldGetConfig := getConfig
			attempt := 0
			quotaStreak := 0 // сколько раз подряд VK ответил «квота исчерпана»

			for {
				if ctx.Err() != nil {
					return
				}
				// 2.2.16: экран выключен, трафик идёт напрямую — лишние потоки VK спят.
				if !vkReserveWait(ctx, d, groupID, idx) {
					return
				}

				getConf := false
				if shouldGetConfig && atomic.LoadInt32(&configSent) == 0 {
					getConf = atomic.CompareAndSwapInt32(&configRequestInFlight, 0, 1)
				}
				var cc chan<- string
				if getConf {
					cc = configCh
				}

				// После массового обрыва старые креды часто уже не работают:
				// один поток группы берёт свежие, остальные ждут его.
				if e, old := credsEpoch.Load(), groupCredsEpoch.Load(); attempt > 0 && old != e {
					if groupCredsEpoch.CompareAndSwap(old, e) && getVkAuthMode() != "account" {
						// Приложение решает, перезапускать ли транспорт после смены
						// сети: ждём его решения, иначе запрос кредов обрывается на
						// полпути (журнал 11.12, 06:46: «context canceled»).
						if !waitNetChangeSettled(ctx) {
							return
						}
						refreshCreds("массового обрыва")
					}
				}
				// Переподключение волнами: сначала по 2 потока на группу, остальные
				// ждут, пока они поднимутся (до 8 с) — иначе 18 потоков разом бьются
				// в ещё не ожившие relay и падают снова.
				if attempt > 0 && !firstWave && health.recovering(time.Now()) {
					waitUntil := time.Now().Add(recoveryWaveWait)
					for health.recovering(time.Now()) && time.Now().Before(waitUntil) {
						select {
						case <-time.After(200 * time.Millisecond):
						case <-ctx.Done():
							return
						}
					}
					select {
					case <-time.After(time.Duration(rand.Intn(3000)) * time.Millisecond):
					case <-ctx.Done():
						return
					}
				}

				credsMu.RLock()
				credsSnapshot := *creds
				credsSnapshot.TurnURLs = cloneStringSlice(creds.TurnURLs)
				credsMu.RUnlock()

				sessStarted := time.Now()
				sctx, scancel, reserveCut := vkReserveSession(ctx, d, groupID, idx)
				configDelivered, sessErr := RunSession(sctx, tp, peer, d, localPort,
					getConf, cc, wid, &credsSnapshot, deviceID, password, stats, allocateTicker.C,
					handshakeTimeoutFor(attempt))
				scancel()
				if reserveCut() && ctx.Err() == nil {
					// Сессию закрыла экономия, а не ошибка: без счёта попыток.
					if getConf && !configDelivered {
						atomic.StoreInt32(&configRequestInFlight, 0)
					}
					attempt = 0
					continue
				}

				quotaRetry := false
				fastRetry := false
				netDown := false
				if getConf {
					if configDelivered {
						atomic.StoreInt32(&configSent, 1)
					} else {
						atomic.StoreInt32(&configRequestInFlight, 0)
					}
				}

				if sessErr != nil {
					if ctx.Err() != nil {
						return
					}
					health.noteError(time.Now(), sessErr)
					errStr := sessErr.Error()
					errStrLower := strings.ToLower(errStr)
					fastRetry = strings.Contains(errStrLower, "broken pipe") ||
						strings.Contains(errStrLower, "connection reset by peer") ||
						strings.Contains(errStrLower, "unexpected eof")
					// Сети нет (сменилась или пропала) — попытку не засчитываем:
					// поток ни при чём, ждём сеть (журнал 11.12, 18:13).
					netDown = isNetDownErr(errStrLower)

					turnAllocAttrMissing := strings.Contains(errStrLower, "turn allocate") &&
						strings.Contains(errStrLower, "attribute not found")
					isTurnQuota := strings.Contains(errStrLower, "quota") || strings.Contains(errStr, "486")
					quotaRetry = isTurnQuota
					turnCredRefreshNeeded := !isTurnQuota && (turnAllocAttrMissing || turnCredsRejected(errStrLower))

					if hint := workerErrorHint(sessErr); hint != "" {
						errStr += " | " + hint
					} else if strings.Contains(errStrLower, "rate limit") ||
						strings.Contains(errStrLower, "flood control") ||
						strings.Contains(errStrLower, "ip mismatch") ||
						strings.Contains(errStrLower, "error 29") {
						errStr += " (ошибка со стороны ВК)"
					}

					if strings.Contains(errStr, "хеш мёртв") ||
						strings.Contains(errStr, "FATAL_AUTH") {
						log.Printf("[ВОРКЕР #%d] Фатальная ошибка: %s", wid, errStr)
						return
					}

					if !netDown || attempt == 0 {
						attempt++
					}
					if isTurnQuota {
						quotaStreak++
						log.Printf("[ВОРКЕР #%d] [TURN] Квота relay исчерпана (%d-й раз подряд), повтор через %v: %s", wid, quotaStreak, quotaRetryDelay(quotaStreak).Truncate(time.Second), errStr)
						// Повторный отказ: на этих кредах слотов нет — берём
						// свежие (у них своя квота). В режиме аккаунта VK креды
						// выдаёт приложение через авторизацию — его не дёргаем.
						// Креды прошлого запуска: его потоки (сеть пропала) ещё держат
						// слоты, ждать бесполезно — новый гость сразу (журнал 11.12, 06:52).
						earlier := quotaStreak == 1 && getVkAuthMode() == vkAuthModeTeams && teamsCredsFromEarlierRun(hash, credStreamID)
						if earlier {
							log.Printf("[TURN] Группа #%d: квоту держат потоки прошлого запуска — беру нового гостя VK Teams", groupID)
						}
						if (quotaStreak >= 2 || earlier) && getVkAuthMode() != "account" {
							refreshCreds("TURN quota")
						}
					} else if turnAllocAttrMissing {
						log.Printf("[ВОРКЕР #%d] [TURN] Allocate вернул неполный ответ, обновляем TURN-креды и повторяем (попытка %d): %s", wid, attempt, errStr)
						refreshCreds("TURN Allocate attribute-not-found")
					} else if turnCredRefreshNeeded {
						log.Printf("[ВОРКЕР #%d] [TURN] Ошибка allocation/кредов, обновляем TURN-креды и повторяем (попытка %d): %s", wid, attempt, errStr)
						refreshCreds("TURN allocation error")
					} else {
						workerErrors.add(wid, attempt, errStr)
					}

					// Если ошибка STUN (credentials invalid), воркер не сможет переподключиться. Завершаем.
					isStunDeath := strings.Contains(errStrLower, "error 29") ||
						strings.Contains(errStrLower, "cannot create socket")

					if isStunDeath {
						log.Printf("[ВОРКЕР #%d] Невосстановимая TURN/STUN ошибка, завершение: %s", wid, errStr)
						return
					}
				}

				if ctx.Err() != nil {
					return
				}

				// Поток поработал и упал — это новый сбой, а не серия неудач.
				if time.Since(sessStarted) > 60*time.Second {
					attempt = 1
				}
				if !quotaRetry {
					quotaStreak = 0
				}
				retryDelay := workerRetryDelay(attempt)
				if quotaRetry {
					retryDelay = quotaRetryDelay(quotaStreak)
				} else if netDown {
					retryDelay = netDownRetryDelay
				} else if fastRetry {
					retryDelay = time.Duration(1+rand.Intn(3)) * time.Second
				}
				select {
				case <-time.After(retryDelay):
				case <-ctx.Done():
					return
				}
				// 2.2.65: сети нет — ждём её, а не перебираем попытки (net_wait.go).
				if netDown && !waitRoute(ctx) {
					return
				}
				// Сеть только что сменилась — не переподключаемся, пока она
				// не устоится: иначе попытки уходят в ещё не готовую сеть.
				if !waitNetChangeSettled(ctx) {
					return
				}
			}
		}(wid, workerDelay)
	}

	wg.Wait()
	log.Printf("[ГРУППА #%d] Все воркеры группы завершились.", groupID)
}

// ParseHashes — парсит строку хешей
func ParseHashes(raw string) []string {
	var result []string
	seen := make(map[string]struct{})
	for _, h := range strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == ';' || r == '\n' || r == '\r' || r == '\t' || r == ' '
	}) {
		h = normalizeVKJoinHash(h)
		if h != "" {
			if _, exists := seen[h]; exists {
				continue
			}
			seen[h] = struct{}{}
			result = append(result, h)
		}
	}
	return result
}

func normalizeVKJoinHash(input string) string {
	s := strings.Trim(strings.TrimSpace(input), "<>\"'")
	if s == "" {
		return ""
	}

	lower := strings.ToLower(s)
	if idx := strings.Index(lower, "/call/join/"); idx >= 0 {
		s = s[idx+len("/call/join/"):]
	} else if strings.HasPrefix(lower, "http://") || strings.HasPrefix(lower, "https://") {
		return ""
	}

	if idx := strings.IndexAny(s, "?#/"); idx != -1 {
		s = s[:idx]
	}
	return strings.Trim(strings.TrimSpace(s), "/")
}

// TurnParams — конфигурация TURN
type TurnParams struct {
	// Hosts: свои TURN-адреса (-turn), заменяют хост VK по кругу между
	// сессиями — см. selectTurnTarget.
	Hosts    []string
	Port     string
	Hashes   []string
	WrapKey  []byte // Password-derived WRAP key (32 bytes), nil = disabled
	ObfsMode string // "audio" or "video" — RTP masking mode
	// NoDTLS: пропустить DTLS и идти RTP-obfs AEAD напрямую поверх TURN relay.
	// Требует сервер, который умеет принимать прямые (без DTLS) сессии на
	// отдельном порту/слушателе — см. server/main.go -listen-direct.
	NoDTLS bool
	// RawMode: raw-IP без WireGuard (см. server/main.go -listen-raw, handleConnRaw).
	// Подразумевает NoDTLS — сервер на -listen-raw DTLS не понимает.
	RawMode bool
	// Transport: как подключаться к TURN-relay VK — udp или tcp (см.
	// turn_endpoint.go). На некоторых сетях (замечено на Ростелекоме) UDP до
	// TURN душится провайдером агрессивнее, чем TCP на тот же relay.
	Transport string
	// Direct: поток идёт прямо к серверу, без TURN VK (2.2.9, direct_route.go).
	Direct bool
}

// Credentials — учетные данные TURN
type Credentials struct {
	User          string
	Pass          string
	TurnURLs      []string
	CacheStreamID int
}

// Calls VK reported as gone during this run; groups skip them.
var deadHashes sync.Map

func markDeadHash(h string)    { deadHashes.Store(h, true) }
func isDeadHash(h string) bool { _, ok := deadHashes.Load(h); return ok }

// turnCredsRejected: relay не принял ключи (кончился их срок или отозваны) —
// без новых поток повторяет отказ без конца (журнал 24.12: 401 после 7,5 часов).
func turnCredsRejected(errLower string) bool {
	for _, s := range []string{"error 401", "turn allocate auth", "invalid credential",
		"stale nonce", "allocation mismatch", "error 508"} {
		if strings.Contains(errLower, s) {
			return true
		}
	}
	return false
}
