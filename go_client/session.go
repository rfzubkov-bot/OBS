package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"log"
	"math/rand"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/dtls/v3"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
	"github.com/pion/logging"
	"github.com/pion/transport/v5/stdnet"
	"github.com/pion/turn/v5"
)

const (
	workerSendBuf      = 128
	sessionReadTimeout = 30 * time.Minute // Increased from 60s to 30min
	readBufSize        = 1600
	socketBufSize      = 625 * 1024
	keepaliveByte      = 0xFF // keepalive marker (DTLS-level или прямой obfs-кадр)
	// keepaliveProbeByte — последний байт keepalive потока в карантине: сервер
	// не шлёт в такой поток входящий трафик, пока не придёт обычный keepalive.
	keepaliveProbeByte = 0xFE
	// keepaliveInterval и режим экрана — в liveness.go.
	// keepaliveMinSize/keepaliveMaxSize: keepalive-пакет теперь не
	// фиксированного размера (было 1 байт постоянно) — случайная длина
	// 25-44 байта имитирует "тишину" OPUS в реальном звонке; постоянный
	// размер через равные интервалы — легко узнаваемый паттерн для DPI.
	keepaliveMinSize = 25
	keepaliveMaxSize = 20 // диапазон добавки к keepaliveMinSize (rand.Intn(20))
)

// obfsDirectConn — net.Conn поверх TURN relay БЕЗ DTLS.
//
// RTP-obfs (ChaCha20-Poly1305/AES-GCM AEAD, obfs.go) уже даёт полноценное
// шифрование+аутентификацию каждого пакета. DTLS поверх него был чистым
// оверхедом: self-signed сертификат с InsecureSkipVerify не добавлял
// реальной защиты, зато удваивал AEAD-обработку на пакет и требовал
// отдельного хендшейка (см. handshakeSem) на каждую из 9 воркер-сессий.
// Используется только когда tp.NoDTLS=true И useWrap=true (иначе тут вообще
// нет шифрования — тогда обязателен DTLS, см. ветку ниже).
type obfsDirectConn struct {
	relay      net.PacketConn
	peer       net.Addr
	wrapKey    []byte
	cfg        *ObfsConfig
	writeState *ObfsState
	replay     replayWindow
}

func (c *obfsDirectConn) Read(b []byte) (int, error) {
	wire := make([]byte, len(b)+128)
	for {
		n, _, err := c.relay.ReadFrom(wire)
		if err != nil {
			return 0, err
		}
		if !obfsIsRTPPacket(wire[:n]) {
			continue
		}
		m, unwrapErr := obfsUnwrapPacket(c.wrapKey, wire[:n], b)
		if unwrapErr != nil {
			continue
		}
		if !c.replay.accept(c.wrapKey, wire[:n]) {
			continue
		}
		if obfsHasExtension(wire[:n]) {
			c.writeState.EnableExtension()
			if c.cfg.Unified && obfsPeerAcceptsDual(wire[:n]) && c.writeState.EnableDual(c.wrapKey, c.cfg.SSRC) {
				log.Printf("[ПРЯМОЙ] RTP: голос и видео идут отдельными потоками")
			}
		}
		return m, nil
	}
}

func (c *obfsDirectConn) Write(b []byte) (int, error) {
	wrapped, err := obfsWrapPacket(c.wrapKey, b, c.cfg, c.writeState)
	if err != nil {
		return 0, err
	}
	if _, err := c.relay.WriteTo(wrapped, c.peer); err != nil {
		return 0, err
	}
	return len(b), nil
}

func (c *obfsDirectConn) Close() error                       { return nil }
func (c *obfsDirectConn) LocalAddr() net.Addr                { return c.relay.LocalAddr() }
func (c *obfsDirectConn) RemoteAddr() net.Addr               { return c.peer }
func (c *obfsDirectConn) SetDeadline(t time.Time) error      { return c.relay.SetDeadline(t) }
func (c *obfsDirectConn) SetReadDeadline(t time.Time) error  { return c.relay.SetReadDeadline(t) }
func (c *obfsDirectConn) SetWriteDeadline(t time.Time) error { return c.relay.SetWriteDeadline(t) }

// goodbyeWait — сколько ждать отправки прощания: по TCP до relay запись может
// встать на мёртвой сети, закрытие соединения её отпустит.
const goodbyeWait = 500 * time.Millisecond

// sayGoodbye просит сервер сразу убрать этот raw-поток.
func sayGoodbye(conn net.Conn, deviceID string) {
	_ = conn.SetWriteDeadline(time.Now().Add(goodbyeWait))
	sent := make(chan struct{})
	go func() {
		defer close(sent)
		_, _ = conn.Write([]byte("DISCONNECT_RAW:" + deviceID))
	}()
	select {
	case <-sent:
	case <-time.After(goodbyeWait):
	}
}

// handshakeSem ограничивает одновременные DTLS-рукопожатия. Было 3: на
// 18+ потоках рукопожатия шли тройками, а одно зависшее держало слот до
// таймаута. Рукопожатие — несколько пакетов через VK и одна ECDSA-подпись,
// так что 16 параллельно не нагружают даже слабый телефон.
var handshakeSem = make(chan struct{}, 16)

// dtlsHandshakeTimeout — сколько ждать рукопожатие. Через VK оно занимает
// доли секунды; если за 20 с (с повтором полётов каждые 0,5 с) не прошло —
// дальше ждать бесполезно, лучше переподключить поток. Было 50 с.
const dtlsHandshakeTimeout = 20 * time.Second

// dtlsFlightInterval — как часто DTLS повторяет потерянный полёт
// (по умолчанию в pion 1 с).
const dtlsFlightInterval = 500 * time.Millisecond

// serverAnswerWait — сколько в прямом режиме ждать ответа сервера на
// keepalive после выдачи relay. Живой сервер отвечает за доли секунды.
const serverAnswerWait = 5 * time.Second

// awaitServerAnswer шлёт keepalive и ждёт любого пакета от сервера. Пакет
// данных, пришедший раньше ответа, теряется — это один пакет при подключении
// потока, его повторит TCP внутри туннеля.
func awaitServerAnswer(conn net.Conn, deviceID string, wait time.Duration) error {
	size := keepaliveMinSize + rand.Intn(keepaliveMaxSize)
	pkt := make([]byte, size)
	pkt[0] = keepaliveByte
	copy(pkt[1:17], []byte(deviceID))
	for i := 17; i < size; i++ {
		pkt[i] = keepaliveByte
	}
	deadline := time.Now().Add(wait)
	_ = conn.SetDeadline(deadline)
	defer conn.SetDeadline(time.Time{})
	buf := make([]byte, readBufSize)
	next := time.Now()
	for time.Now().Before(deadline) {
		if !time.Now().Before(next) {
			if _, err := conn.Write(pkt); err != nil {
				return fmt.Errorf("SERVER_SILENT: keepalive не отправлен: %w", err)
			}
			next = time.Now().Add(time.Second)
		}
		_ = conn.SetReadDeadline(minTime(deadline, next))
		if n, err := conn.Read(buf); err == nil && n > 0 {
			return nil
		} else if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			return fmt.Errorf("SERVER_SILENT: %w", err)
		}
	}
	return fmt.Errorf("SERVER_SILENT: VK выдал relay, а сервер не ответил за %d с", int(wait.Seconds()))
}

func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

// NullLoggerFactory подавляет логи pion
type NullLoggerFactory struct{}

func (n *NullLoggerFactory) NewLogger(_ string) logging.LeveledLogger { return &NullLogger{} }

type NullLogger struct{}

func (n *NullLogger) Trace(_ string)                    {}
func (n *NullLogger) Tracef(_ string, _ ...interface{}) {}
func (n *NullLogger) Debug(_ string)                    {}
func (n *NullLogger) Debugf(_ string, _ ...interface{}) {}
func (n *NullLogger) Info(_ string)                     {}
func (n *NullLogger) Infof(_ string, _ ...interface{})  {}
func (n *NullLogger) Warn(_ string)                     {}
func (n *NullLogger) Warnf(_ string, _ ...interface{})  {}
func (n *NullLogger) Error(_ string)                    {}
func (n *NullLogger) Errorf(_ string, _ ...interface{}) {}

func RunSession(
	ctx context.Context,
	tp *TurnParams,
	peer *net.UDPAddr,
	d *Dispatcher,
	localPort string,
	getConfig bool,
	configCh chan<- string,
	sessionID int,
	creds *Credentials,
	deviceID, password string,
	stats *Stats,
	allocateGate <-chan time.Time,
	handshakeTimeout time.Duration,
) (bool, error) {
	configDelivered := false
	var firstWrapUp uint32
	var firstWrapDown uint32
	var firstWireWrite uint32
	var firstWireRead uint32

	var (
		relay    net.PacketConn
		tc       *turn.Client
		turnAddr string
		err      error
	)
	if tp.Direct {
		// 2.2.9: прямой маршрут — обычный UDP-сокет прямо к серверу, без VK.
		turnAddr = "напрямую"
		if olcMode() {
			turnAddr = "МТС Линк"
			relay, err = dialOlc(ctx, peer)
		} else {
			relay, err = listenDirectUDP(peer)
		}
		if err != nil {
			return false, err
		}
		defer relay.Close()
	} else {
		var cleanup func()
		relay, tc, turnAddr, cleanup, err = openTURNRelay(ctx, tp, peer, sessionID, creds, allocateGate)
		if err != nil {
			return false, err
		}
		defer cleanup()
	}

	sessCtx, sessCancel := context.WithCancel(ctx)
	defer sessCancel()

	// Keepalive goroutine (TURN binding request)
	var sessionWg sync.WaitGroup
	sessionWg.Add(1)
	go func() {
		defer sessionWg.Done()
		t := time.NewTicker(10 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-sessCtx.Done():
				return
			case <-t.C:
				if tc != nil {
					tc.SendBindingRequest()
				}
			}
		}
	}()

	useWrap := len(tp.WrapKey) == wrapKeyLen

	var activeConn net.Conn
	var relayWg sync.WaitGroup

	if useWrap && (tp.NoDTLS || tp.RawMode) {
		// ─── Прямой режим: RTP-obfs AEAD прямо поверх TURN relay, без DTLS ───
		obfsCfg, obfsErr := NewObfsConfig(tp.ObfsMode)
		if obfsErr != nil {
			return false, fmt.Errorf("RTP-obfs config: %w", obfsErr)
		}
		obfsWriteState, obfsErr := NewObfsState()
		if obfsErr != nil {
			return false, fmt.Errorf("RTP-obfs state: %w", obfsErr)
		}
		obfsWriteState.OfferExtension()
		activeConn = &obfsDirectConn{
			relay:      relay,
			peer:       peer,
			wrapKey:    tp.WrapKey,
			cfg:        obfsCfg,
			writeState: obfsWriteState,
		}
		log.Printf("[ВОРКЕР #%d] [ПРЯМОЙ] Без DTLS, только RTP-obfs AEAD ✓", sessionID)
	} else {
		// ─── Классический режим: DTLS поверх RTP-obfs (обратная совместимость) ───
		pipeA, pipeB := newLossyPipe(lossyPipeLimit)
		defer pipeA.Close()
		defer pipeB.Close()

		var dtlsObfsCfg *ObfsConfig
		var obfsWriteState *ObfsState
		if useWrap {
			dtlsObfsCfg, err = NewObfsConfig(tp.ObfsMode)
			if err != nil {
				return false, fmt.Errorf("RTP-obfs config: %w", err)
			}
			obfsWriteState, err = NewObfsState()
			if err != nil {
				return false, fmt.Errorf("RTP-obfs state: %w", err)
			}
			obfsWriteState.OfferExtension()
		}

		relayWg.Add(2)
		stopRelay := context.AfterFunc(sessCtx, func() {
			_ = relay.SetDeadline(time.Now())
			_ = pipeA.SetDeadline(time.Now())
		})
		defer stopRelay()

		// relay → pipeA (UNWRAP: strip RTP header + decrypt)
		go func() {
			defer relayWg.Done()
			defer sessCancel()
			// Max incoming: RTP header (12) + AEAD tag (16) + padding.
			readBufLen := readBufSize + 128
			buf := make([]byte, readBufLen)
			plain := make([]byte, readBufSize)
			var replay replayWindow
			for {
				n, _, readErr := relay.ReadFrom(buf)
				if readErr != nil {
					return
				}
				payload := buf[:n]
				if useWrap {
					if !obfsIsRTPPacket(payload) {
						log.Printf("[СЕССИЯ #%d] OBFS unwrap: unexpected packet (n=%d)", sessionID, n)
						continue
					}
					m, wrapErr := obfsUnwrapPacket(tp.WrapKey, payload, plain)
					if wrapErr != nil {
						log.Printf("[СЕССИЯ #%d] OBFS unwrap: %v (n=%d)", sessionID, wrapErr, n)
						continue
					}
					if !replay.accept(tp.WrapKey, payload) {
						continue
					}
					if obfsWriteState != nil && obfsHasExtension(payload) {
						obfsWriteState.EnableExtension()
						if dtlsObfsCfg.Unified && obfsPeerAcceptsDual(payload) && obfsWriteState.EnableDual(tp.WrapKey, dtlsObfsCfg.SSRC) {
							log.Printf("[СЕССИЯ #%d] RTP: голос и видео идут отдельными потоками", sessionID)
						}
					}
					payload = plain[:m]
				}
				if atomic.CompareAndSwapUint32(&firstWrapUp, 0, 1) {
					log.Printf("[СЕССИЯ #%d] [ДЕБАГ] Успешно расшифрован/получен ПЕРВЫЙ пакет от TURN Relay (%d байт)", sessionID, len(payload))
				}
				if _, writeErr := pipeA.WriteTo(payload, peer); writeErr != nil {
					return
				}
			}
		}()

		// pipeA → relay (WRAP: add RTP header + encrypt)
		go func() {
			defer relayWg.Done()
			defer sessCancel()
			b := make([]byte, readBufSize)
			for {
				n, _, readErr := pipeA.ReadFrom(b)
				if readErr != nil {
					return
				}
				out := b[:n]
				if useWrap {
					if dtlsObfsCfg != nil && obfsWriteState != nil {
						wrapped, wrapErr := obfsWrapPacket(tp.WrapKey, out, dtlsObfsCfg, obfsWriteState)
						if wrapErr != nil {
							log.Printf("[СЕССИЯ #%d] OBFS wrap: %v", sessionID, wrapErr)
							return
						}
						out = wrapped
					}
				}
				if atomic.CompareAndSwapUint32(&firstWrapDown, 0, 1) {
					log.Printf("[СЕССИЯ #%d] [ДЕБАГ] Успешно зашифрован/отправлен ПЕРВЫЙ пакет на TURN Relay (%d байт)", sessionID, len(out))
				}
				if _, writeErr := relay.WriteTo(out, peer); writeErr != nil {
					return
				}
			}
		}()

		// DTLS с поддержкой Connection ID (без SNI)
		cert, err := selfsign.GenerateSelfSigned()
		if err != nil {
			return false, fmt.Errorf("генерация сертификата: %w", err)
		}

		// Acquire handshake semaphore
		select {
		case handshakeSem <- struct{}{}:
		case <-sessCtx.Done():
			return false, sessCtx.Err()
		}

		dtlsCfg := &dtls.Config{
			Certificates:           []tls.Certificate{cert},
			InsecureSkipVerify:     true,
			ExtendedMasterSecret:   dtls.RequireExtendedMasterSecret,
			ReplayProtectionWindow: dtlsReplayWindow,
			CipherSuites:           []dtls.CipherSuiteID{dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
			ConnectionIDGenerator:  dtls.OnlySendCIDGenerator(),
			MTU:                    1100,
			FlightInterval:         dtlsFlightInterval,
			// No ServerName (SNI) — less detectable by DPI
		}

		dtlsConn, err := dtls.Client(pipeB, peer, dtlsCfg)
		if err != nil {
			<-handshakeSem
			return false, fmt.Errorf("DTLS клиент: %w", err)
		}

		if handshakeTimeout <= 0 {
			handshakeTimeout = dtlsHandshakeTimeout
		}
		hctx, hcancel := context.WithTimeout(sessCtx, handshakeTimeout)
		log.Printf("[ВОРКЕР #%d] [DTLS] Рукопожатие (Handshake)...", sessionID)
		err = dtlsConn.HandshakeContext(hctx)
		hcancel()
		<-handshakeSem // RELEASE SEMAPHORE IMMEDIATELY AFTER HANDSHAKE

		if err != nil {
			dtlsConn.Close()
			if useWrap {
				errStr := strings.ToLower(err.Error())
				if strings.Contains(errStr, "deadline") || strings.Contains(errStr, "timeout") {
					return false, fmt.Errorf("WRAP_AUTH_TIMEOUT: DTLS timeout %d с, пароль/WRAP не подтверждён", int(handshakeTimeout.Seconds()))
				}
			}
			return false, fmt.Errorf("DTLS хендшейк: %w", err)
		}
		log.Printf("[ВОРКЕР #%d] [DTLS] Соединение установлено ✓", sessionID)
		activeConn = dtlsConn
	}
	defer activeConn.Close()

	// 2.2.59: прямой поток, который ещё ждёт настроек, не активен: при закрытом
	// прямом пути приложение показало бы «Подключено».
	directConf := tp.Direct && getConfig
	if !directConf {
		stats.addActive(streamKind(tp, sessionID), 1)
		defer stats.addActive(streamKind(tp, sessionID), -1)
	}

	// Запрос конфига
	if getConfig && configCh != nil && tp.RawMode {
		ip, dnsCSV, mtu, confErr := RequestRawConfig(activeConn, deviceID, password, connGeneration)
		if confErr != nil {
			errStr := confErr.Error()
			if strings.Contains(errStr, "FATAL_AUTH") {
				return false, confErr
			}
			// Молчание прямого пути — ещё не «на сервере нет RAW»: он может быть закрыт.
			if ne := net.Error(nil); !tp.Direct && errors.As(confErr, &ne) && ne.Timeout() {
				rawConfUnanswered.Store(true)
			}
			// Without the config the phone has no VPN interface: drop this stream
			// so it reconnects and asks again, instead of counting as "ready".
			return false, fmt.Errorf("нет RAW-настроек от сервера: %w", confErr)
		} else if ip != "" {
			conf := fmt.Sprintf("RAWCONF:%s|%s|%d", ip, dnsCSV, mtu)
			select {
			case configCh <- conf:
				configDelivered = true
				log.Printf("[ВОРКЕР #%d] RAW-конфиг получен (ip=%s)", sessionID, ip)
			default:
				configDelivered = true
				log.Printf("[ВОРКЕР #%d] RAW-конфиг уже был доставлен другим воркером", sessionID)
			}
		} else {
			log.Printf("[ВОРКЕР #%d] Сервер ещё не назначил raw IP, повторим позже", sessionID)
		}
		if directConf {
			stats.addActive(streamKind(tp, sessionID), 1)
			defer stats.addActive(streamKind(tp, sessionID), -1)
		}
	} else if getConfig && configCh != nil {
		conf, confErr := RequestConfig(activeConn, localPort, deviceID, password)
		if confErr != nil {
			errStr := confErr.Error()
			if strings.Contains(errStr, "FATAL_AUTH") {
				return false, confErr
			}
			log.Printf("[ВОРКЕР #%d] Ошибка конфига: %v", sessionID, confErr)
		} else if conf != "" {
			select {
			case configCh <- conf:
				configDelivered = true
				log.Printf("[ВОРКЕР #%d] Конфиг получен", sessionID)
			default:
				configDelivered = true
				log.Printf("[ВОРКЕР #%d] Конфиг уже был доставлен другим воркером", sessionID)
			}
		} else {
			log.Printf("[ВОРКЕР #%d] Сервер ещё не выдал WireGuard-конфиг, повторим позже", sessionID)
		}
	} else if !tp.RawMode && shouldRecheckWgConfig(time.Now()) {
		conf, confErr := RequestConfig(activeConn, localPort, deviceID, password)
		if confErr != nil {
			if strings.Contains(confErr.Error(), "FATAL_AUTH") {
				return false, confErr
			}
			log.Printf("[ВОРКЕР #%d] Проверка конфига не удалась: %v", sessionID, confErr)
		} else {
			refreshWgConfigFrom(sessionID, conf)
		}
	} else {
		// Поколение — только в raw-режиме: даунлинк по потокам раздаёт серверный
		// rawRouter; WG-путь сервера его не использует.
		var gen int64
		if tp.RawMode {
			gen = connGeneration
		}
		if authErr := SendAuth(activeConn, deviceID, password, gen); authErr != nil {
			log.Printf("[ВОРКЕР #%d] Ошибка авторизации: %v", sessionID, authErr)
		}
		// Прямой режим: relay от VK ещё не значит, что сервер на связи (журнал
		// 09.12, 10:03 — потоки по кругу «готовы» и через 15 с мертвы). Если
		// сервер умеет отвечать на keepalive, ждём ответа, прежде чем давать
		// потоку трафик.
		if useWrap && (tp.NoDTLS || tp.RawMode) && serverAnswersKeepalive.Load() {
			if vErr := awaitServerAnswer(activeConn, deviceID, serverAnswerWait); vErr != nil {
				return false, vErr
			}
		}
	}

	log.Printf("[ВОРКЕР #%d] [READY] Туннель готов к работе ✓", sessionID)
	if !tp.Direct {
		teamsMarkReady()
		health.noteReady()
	}
	resetEpoch := tunnelResetEpoch.Load()
	defer func() {
		// Работавший поток умер (не выход клиента): в учёт массовых обрывов.
		// Потоки, снятые нами же из-за стоящего туннеля, — не обрыв.
		if !tp.Direct && ctx.Err() == nil && tunnelResetEpoch.Load() == resetEpoch {
			health.noteDeath(time.Now(), turnAddr, (sessionID-1)/workersPerGroup+1)
		}
	}()

	// Регистрация в диспетчере
	liveness := newSessionLiveness(time.Now())
	slot := &WorkerSlot{
		ID:     sessionID,
		SendCh: make(chan []byte, workerSendBuf),
		PrioCh: make(chan []byte, prioBuf),
		Live:   liveness,
		Direct: tp.Direct,
	}
	d.Register(slot)
	defer d.Unregister(slot)

	// Proxy activeConn ↔ Dispatcher
	var proxyWg sync.WaitGroup
	proxyWg.Add(3) // +1 for keepalive goroutine
	sessionErrCh := make(chan error, 1)

	connStopped := make(chan struct{})
	stopConn := context.AfterFunc(sessCtx, func() {
		_ = activeConn.SetDeadline(time.Now())
		close(connStopped)
	})
	defer stopConn()

	// Keepalive: prevents TURN allocation timeout and idle disconnect.
	// Пакет не пишется напрямую в activeConn (это была бы вторая горутина,
	// конкурирующая за conn с основным Writer'ом ниже) — кладётся в
	// slot.PrioCh неблокирующе, тем же путём, что и мелкие ACK-пакеты, и
	// уходит через единственную writer-горутину.
	go func() {
		defer proxyWg.Done()
		t := time.NewTicker(livenessTick)
		defer t.Stop()

		didBytes := make([]byte, 16)
		copy(didBytes, deviceID)
		planner := newLivenessPlanner(liveness, time.Now())
		var kaSeq uint32

		for {
			select {
			case <-sessCtx.Done():
				return
			case now := <-t.C:
				if tunnelResetEpoch.Load() != resetEpoch {
					// Стоял весь туннель — снимаем и этот поток (tunnel_health.go).
					select {
					case sessionErrCh <- fmt.Errorf("весь туннель стоял — переподключаю поток"):
					default:
					}
					sessCancel()
					return
				}
				st := planner.step(now, lowPowerMode.Load())
				draining := isDraining(sessCtx)
				if draining {
					st.slow = true // группа засыпает: трафик идёт мимо, потом сессия закроется
				}
				if st.dead {
					log.Printf("[ВОРКЕР #%d] Сервер не отвечает %d с — поток мёртв, переподключаем", sessionID, int(st.silent.Seconds()))
					select {
					case sessionErrCh <- fmt.Errorf("поток не отвечает %d с", int(st.silent.Seconds())):
					default:
					}
					sessCancel()
					return
				}
				switched := d.SetSlow(slot, st.slow)
				if switched && !draining {
					if st.slow {
						quarantineLog.note(true, fmt.Sprintf("#%d (%.1f с)", sessionID, st.unanswered.Seconds()))
					} else {
						quarantineLog.note(false, fmt.Sprintf("#%d (%d мс)", sessionID, usToMs(liveness.rttUs.Load())))
					}
				}
				// Поток сменил роль (direct_route.go): сразу keepalive, чтобы сервер
				// узнал, слать ли по нему входящий трафик.
				kick := slot.kick.Swap(false) || (switched && draining)
				if !st.sendKeepalive && !kick {
					continue
				}
				size := keepaliveMinSize + rand.Intn(keepaliveMaxSize)
				pkt := getPktBuf(size)
				pkt[0] = keepaliveByte
				copy(pkt[1:17], didBytes)
				for i := 17; i < size; i++ {
					pkt[i] = keepaliveByte
				}
				if st.slow || slot.Standby.Load() {
					// Поток в запасе (2.2.9) — тоже: сервер не шлёт по нему трафик.
					// Проверка потока в карантине: новый сервер не шлёт в него
					// входящий трафик (server/raw.go), старый просто ответит.
					pkt[size-1] = keepaliveProbeByte
				}
				putLossMark(pkt, kaSeq+1, liveness.pongs.Load())
				select {
				case slot.PrioCh <- pkt:
					kaSeq++
					liveness.noteKeepaliveSent(time.Now())
				default:
					putPktBuf(pkt)
				}
			}
		}
	}()

	// Writer: dispatcher → activeConn. PrioCh (мелкие пакеты/ACK) всегда
	// проверяется первым, минуя SendCh с обычными данными — иначе ACK может
	// простоять в очереди за большим chunk'ом данных.
	go func() {
		defer proxyWg.Done()
		defer sessCancel()
		defer func() {
			for {
				select {
				case p := <-slot.PrioCh:
					putPktBuf(p)
				default:
					goto drainSend
				}
			}
		drainSend:
			for {
				select {
				case p := <-slot.SendCh:
					putPktBuf(p)
				default:
					return
				}
			}
		}()
		for {
			var pkt []byte
			var ok bool
			select {
			case pkt, ok = <-slot.PrioCh:
			default:
				select {
				case <-sessCtx.Done():
					return
				case pkt, ok = <-slot.PrioCh:
				case pkt, ok = <-slot.SendCh:
				}
			}
			if !ok {
				return
			}
			// 3с, не sessionReadTimeout (30 мин). Запись пишет в
			// UDP-сокет к TURN relay, а не читает долгоживущее соединение;
			// 30-минутный дедлайн означал, что зависшая запись (переполненный
			// сокет-буфер ОС, плохая сеть) держала бы Writer колом полчаса,
			// пока очередь SendCh/PrioCh этого воркера копится и/или дропается
			// диспетчером выше (см. readLoop в dispatcher.go).
			_ = activeConn.SetWriteDeadline(time.Now().Add(3 * time.Second))
			if atomic.CompareAndSwapUint32(&firstWireWrite, 0, 1) {
				log.Printf("[ВОРКЕР #%d] [ДЕБАГ] Отправлен ПЕРВЫЙ пакет в соединение (%d байт)", sessionID, len(pkt))
			}
			_, writeErr := activeConn.Write(pkt)
			putPktBuf(pkt)
			if writeErr == nil {
				now := time.Now()
				liveness.noteDataTx(now)
				if tp.Direct {
					liveness.noteTx(now)
				}
			}
			if writeErr != nil {
				// Отдельно не печатаем: та же ошибка придёт в журнал как
				// «transport writer: …» и сведётся с ошибками других потоков
				// (журнал 11.12, 18:13 — по две строки на поток).
				select {
				case sessionErrCh <- fmt.Errorf("transport writer: %w", writeErr):
				default:
				}
				return
			}
		}
	}()

	// Reader: activeConn → dispatcher
	go func() {
		defer proxyWg.Done()
		defer sessCancel()
		b := make([]byte, 2000)
		var loss lossTrack
		for {
			_ = activeConn.SetReadDeadline(time.Now().Add(sessionReadTimeout))
			if sessCtx.Err() != nil {
				return // остановка уже была: этот дедлайн затёр бы её
			}
			n, readErr := activeConn.Read(b)
			if readErr != nil {
				if sessCtx.Err() != nil {
					return
				}
				if ne, ok := readErr.(net.Error); ok && ne.Timeout() {
					continue
				}
				log.Printf("[ВОРКЕР #%d] Ошибка Reader: %v", sessionID, readErr)
				select {
				case sessionErrCh <- fmt.Errorf("transport reader: %w", readErr):
				default:
				}
				return
			}

			// Ответ сервера на keepalive — пульс для проверки живости.
			if n == 1 && b[0] == keepaliveByte {
				liveness.notePong(time.Now())
				continue
			}
			if seq, received, ok := readLossPong(b[:n]); ok {
				liveness.notePong(time.Now())
				losses.note(tp.Direct, loss.next(seq, received))
				continue
			}
			liveness.noteRx(time.Now())
			liveness.rxBytes.Add(int64(n))

			if atomic.CompareAndSwapUint32(&firstWireRead, 0, 1) {
				log.Printf("[ВОРКЕР #%d] [ДЕБАГ] Получен ПЕРВЫЙ пакет из соединения (%d байт)", sessionID, n)
			}

			pkt := getPktBuf(n)
			copy(pkt, b[:n])
			select {
			case d.ReturnCh <- pkt:
			case <-sessCtx.Done():
				putPktBuf(pkt)
				return
			default:
				// ReturnCh полон — пакет дропается, но эта горутина не
				// блокируется. Раньше здесь не было default: если writeLoop
				// не успевал разгружать ReturnCh (например TUN.Write тормозит
				// на конкретном устройстве), Reader вставал колом на этом
				// select и переставал читать activeConn.Read() вообще — то
				// есть новые пакеты от сервера (включая реальные ответы на
				// пользовательский трафик) переставали вычитываться из
				// UDP-сокета ОС и терялись там, а не здесь. Один раз
				// заполнившийся канал убивал весь дальнейший приём для этого
				// воркера — select должен быть неблокирующим.
				smooth.dropDown.Add(1)
				putPktBuf(pkt)
			}
		}
	}()

	proxyWg.Wait()
	sessCancel()
	if tp.RawMode && ctx.Err() != nil {
		// У сервера нет способа узнать о разрыве, кроме таймаута (90 с): прощаемся
		// последним пакетом, иначе брошенный поток забирает трафик следующего запуска.
		// Ждём connStopped: остановка обрезает и дедлайн записи.
		<-connStopped
		sayGoodbye(activeConn, deviceID)
	}
	relayWg.Wait()
	sessionWg.Wait()
	log.Printf("[СЕССИЯ #%d] Завершена", sessionID)
	select {
	case sessionErr := <-sessionErrCh:
		return configDelivered, sessionErr
	default:
	}
	return configDelivered, nil
}

func RunPing(
	ctx context.Context,
	tp *TurnParams,
	peer *net.UDPAddr,
	creds *Credentials,
) (int64, error) {
	startPing := time.Now()

	target, err := selectTurnTarget(tp, creds.TurnURLs, 0)
	if err != nil {
		return 0, err
	}
	turnAddr := target.Addr

	turnConn, turnConnCloser, err := dialTURNConn(ctx, target)
	if err != nil {
		return 0, err
	}
	defer turnConnCloser.Close()

	var addrFamily turn.RequestedAddressFamily
	if peer.IP.To4() != nil {
		addrFamily = turn.RequestedAddressFamilyIPv4
	} else {
		addrFamily = turn.RequestedAddressFamilyIPv6
	}

	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         turnAddr,
		TURNServerAddr:         turnAddr,
		Conn:                   turnConn,
		Net:                    new(stdnet.Net),
		Username:               creds.User,
		Password:               creds.Pass,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		return 0, err
	}
	defer tc.Close()

	if err = tc.Listen(); err != nil {
		return 0, err
	}

	relay, err := tc.Allocate()
	if err != nil {
		return 0, err
	}
	defer relay.Close()

	pipeA, pipeB := newLossyPipe(lossyPipeLimit)
	defer pipeA.Close()
	defer pipeB.Close()

	sessCtx, sessCancel := context.WithCancel(ctx)
	defer sessCancel()

	var relayWg sync.WaitGroup
	relayWg.Add(2)

	useWrap := len(tp.WrapKey) == wrapKeyLen
	var obfsCfg *ObfsConfig
	var obfsWriteState *ObfsState
	if useWrap {
		obfsCfg, err = NewObfsConfig(tp.ObfsMode)
		if err != nil {
			return 0, fmt.Errorf("RTP-obfs config: %w", err)
		}
		obfsWriteState, err = NewObfsState()
		if err != nil {
			return 0, fmt.Errorf("RTP-obfs state: %w", err)
		}
	}

	// relay → pipeA
	go func() {
		defer relayWg.Done()
		defer sessCancel()
		buf := make([]byte, readBufSize+128)
		plain := make([]byte, readBufSize)
		var replay replayWindow
		for {
			n, _, err := relay.ReadFrom(buf)
			if err != nil {
				return
			}
			payload := buf[:n]
			if useWrap {
				if !obfsIsRTPPacket(payload) {
					continue
				}
				m, err := obfsUnwrapPacket(tp.WrapKey, payload, plain)
				if err != nil {
					continue
				}
				if !replay.accept(tp.WrapKey, payload) {
					continue
				}
				payload = plain[:m]
			}
			_, _ = pipeA.WriteTo(payload, peer)
		}
	}()

	// pipeA → relay
	go func() {
		defer relayWg.Done()
		defer sessCancel()
		b := make([]byte, readBufSize)
		for {
			n, _, err := pipeA.ReadFrom(b)
			if err != nil {
				return
			}
			out := b[:n]
			if useWrap {
				wrapped, err := obfsWrapPacket(tp.WrapKey, out, obfsCfg, obfsWriteState)
				if err != nil {
					return
				}
				out = wrapped
			}
			_, _ = relay.WriteTo(out, peer)
		}
	}()

	cert, err := selfsign.GenerateSelfSigned()
	if err != nil {
		return 0, err
	}

	dtlsCfg := &dtls.Config{
		Certificates:           []tls.Certificate{cert},
		InsecureSkipVerify:     true,
		ExtendedMasterSecret:   dtls.RequireExtendedMasterSecret,
		ReplayProtectionWindow: dtlsReplayWindow,
		CipherSuites:           []dtls.CipherSuiteID{dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
		ConnectionIDGenerator:  dtls.OnlySendCIDGenerator(),
		MTU:                    1100,
		FlightInterval:         dtlsFlightInterval,
	}

	dtlsConn, err := dtls.Client(pipeB, peer, dtlsCfg)
	if err != nil {
		return 0, err
	}
	defer dtlsConn.Close()

	hctx, hcancel := context.WithTimeout(sessCtx, 15*time.Second)
	defer hcancel()

	err = dtlsConn.HandshakeContext(hctx)
	if err != nil {
		return 0, err
	}

	rtt := time.Since(startPing).Milliseconds()
	// Handshake completes -> we have a successful round trip!
	return rtt, nil
}

// openTURNRelay — TURN-часть потока VK: подключение к TURN, Allocate, relay.
// cleanup закрывает всё в обратном порядке (как прежние defer в RunSession).
func openTURNRelay(
	ctx context.Context,
	tp *TurnParams,
	peer *net.UDPAddr,
	sessionID int,
	creds *Credentials,
	allocateGate <-chan time.Time,
) (net.PacketConn, *turn.Client, string, func(), error) {
	var closers []func()
	cleanup := func() {
		for i := len(closers) - 1; i >= 0; i-- {
			closers[i]()
		}
	}
	fail := func(e error) (net.PacketConn, *turn.Client, string, func(), error) {
		cleanup()
		return nil, nil, "", nil, e
	}
	target, err := selectTurnTarget(tp, creds.TurnURLs, sessionID)
	if err != nil {
		return fail(err)
	}
	turnAddr := target.Addr

	turnConn, turnConnCloser, err := dialTURNConn(ctx, target)
	if err != nil {
		return fail(err)
	}
	closers = append(closers, func() { turnConnCloser.Close() })

	log.Printf("[СЕССИЯ #%d] TURN %s (%s)", sessionID, strings.ToUpper(target.Transport), turnAddr)

	// RequestedAddressFamily
	var addrFamily turn.RequestedAddressFamily
	if peer.IP.To4() != nil {
		addrFamily = turn.RequestedAddressFamilyIPv4
	} else {
		addrFamily = turn.RequestedAddressFamilyIPv6
	}

	// Pion's default stdnet.NewNet enumerates network interfaces through
	// NETLINK_ROUTE. Some Huawei/Honor ROMs deny that operation to apps.
	// The zero-value stdnet.Net provides everything this UDP client uses
	// without performing the unnecessary interface enumeration.
	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         turnAddr,
		TURNServerAddr:         turnAddr,
		Conn:                   turnConn,
		Net:                    new(stdnet.Net),
		Username:               creds.User,
		Password:               creds.Pass,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		return fail(fmt.Errorf("TURN клиент: %w", err))
	}
	closers = append(closers, func() { tc.Close() })

	if err = tc.Listen(); err != nil {
		return fail(fmt.Errorf("TURN Listen: %w", err))
	}

	// Глобальный rate-limit на сам момент TURN Allocate (не только на старт
	// горутины воркера, см. workerDelay в group.go) — не более одной новой
	// TURN-аллокации за тик по всей группе, независимо от того, сколько
	// воркеров сейчас готовы её сделать. Без этого стаггеринг старта не
	// спасает: на нестабильной сети (ретраи/задержки Allocate) несколько
	// воркеров всё равно накладываются друг на друга и вместе выжигают
	// VK-квоту (error 486) быстрее, чем должны. Тот же приём использует
	// free-turn-proxy (internal/proxy/udprelay/loop.go, общий 200ms-тикер).
	if allocateGate != nil {
		select {
		case <-allocateGate:
		case <-ctx.Done():
			return fail(ctx.Err())
		}
	}

	relay, err := tc.Allocate()
	if err != nil {
		if isAuthError(err) {
			handleAuthError(creds.CacheStreamID)
		}
		errStr := err.Error()
		if strings.Contains(errStr, "Quota") || strings.Contains(errStr, "486") {
			return fail(fmt.Errorf("TURN квота: %w", err))
		}
		return fail(fmt.Errorf("TURN Allocate: %w", err))
	}
	closers = append(closers, func() { relay.Close() })

	// Reset error count on successful allocation
	getStreamCache(creds.CacheStreamID).errorCount.Store(0)

	log.Printf("[СЕССИЯ #%d] Relay: %s", sessionID, relay.LocalAddr())
	return relay, tc, turnAddr, cleanup, nil
}
