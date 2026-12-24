package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"os"
	"sort"
	"sync/atomic"
	"time"
)

// Прямой маршрут (2.2.9). Без белых списков телефон ходит к серверу напрямую
// (тот же порт raw и то же шифрование RTP-obfs AEAD, что через VK) — скорость
// ограничивают только сеть и сервер, а не relay VK (~20–25 Мбит/с, журналы
// 12.12). Потоки VK держатся в запасе: шлют только keepalive с меткой
// карантина, и сервер не отправляет по ним данные. Прямой путь замолк
// (белые списки, сбой) — за ~2,5 с трафик уходит в потоки VK без перезапуска
// VPN; обратно — когда прямые потоки снова стабильно отвечают.

const (
	directWorkersCount = 4
	directWorkerBase   = 900 // номера прямых потоков в журнале: #901…
	// directSilentSwitch — прямой поток молчит после отправки дольше этого — замолк.
	directSilentSwitch = 2500 * time.Millisecond
	// directFirstUp — первый переход на прямой путь после старта.
	directFirstUp = 3 * time.Second
	// directStableReset — прямой путь проработал столько — счётчик неудач сброшен.
	directStableReset = 10 * time.Minute
	directRouteTick   = 500 * time.Millisecond

	// 2.2.10: выбор по пингу. На домашнем Wi‑Fi (журнал vivo 12.12) прямой
	// путь отвечал за 640–860 мс без нагрузки, а VK — за 130 мс: провайдер
	// тормозит UDP за границу. Пинг пути — минимум за routeRTTWindow медианы
	// потоков: очередь под нагрузкой его не раздувает, пока между всплесками
	// трафика есть хоть один спокойный замер.
	routeRTTWindow = 20 * time.Second
	// directRTTSlackUp — на прямой путь, только если он не медленнее VK больше чем на это.
	directRTTSlackUp = 60 * time.Millisecond
	// directRTTSlackDown — прямой медленнее VK больше чем на это directSlowFor подряд — на VK.
	directRTTSlackDown = 150 * time.Millisecond
	directSlowFor      = 10 * time.Second
	// directBusyBps — прямой путь качает быстрее — он и так хорош, пинг вырос от очереди.
	directBusyBps = 4_000_000
)

func directRouteEnabled() bool { return os.Getenv("OBS_DIRECT_ROUTE") == "1" }

// listenDirectUDP — сокет прямого потока (свой порт на поток: сервер различает
// потоки по адресу). Приложение исключено из VPN — сокет идёт мимо туннеля.
func listenDirectUDP(peer *net.UDPAddr) (net.PacketConn, error) {
	network := "udp4"
	if peer.IP.To4() == nil {
		network = "udp6"
	}
	c, err := net.ListenUDP(network, nil)
	if err != nil {
		return nil, fmt.Errorf("прямой UDP к серверу: %w", err)
	}
	return c, nil
}

// directRetryDelay — пауза перед новой попыткой прямого потока (при белых
// списках попытки идут редко, чтобы не тратить батарею).
func directRetryDelay(fails int) time.Duration {
	steps := []time.Duration{3 * time.Second, 5 * time.Second, 10 * time.Second, 20 * time.Second, 30 * time.Second}
	if fails < len(steps) {
		return steps[fails]
	}
	return 60 * time.Second
}

// directHold — сколько не возвращаться на прямой путь после n-й неудачи подряд.
func directHold(fails int) time.Duration {
	switch {
	case fails <= 1:
		return 30 * time.Second
	case fails == 2:
		return 2 * time.Minute
	case fails == 3:
		return 5 * time.Minute
	}
	return 10 * time.Minute
}

// startDirectRoute запускает прямые потоки и переключатель (только rawtun).
func startDirectRoute(ctx context.Context, tp *TurnParams, peer *net.UDPAddr, d *Dispatcher,
	deviceID, password string, stats *Stats) {
	if !directRouteEnabled() || !tp.RawMode || len(tp.WrapKey) != wrapKeyLen || peer == nil {
		return
	}
	dtp := *tp
	dtp.Direct = true
	log.Printf("[МАРШРУТ] Прямой маршрут включён: пробую сервер напрямую, VK — запасной путь")
	for i := 1; i <= directWorkersCount; i++ {
		go directWorkerLoop(ctx, &dtp, peer, d, directWorkerBase+i, deviceID, password, stats)
	}
	r := newDirectRoute(d)
	if stats != nil {
		r.down = stats.TotalBytesDown.Load
	}
	go r.run(ctx)
}

// whitelistMode — приложение сообщило, что оператор включил белые списки
// (WHITELIST_ON / WHITELIST_OFF из stdin). Прямой путь до сервера тогда закрыт:
// прямые потоки не поднимаем, пока списки не снимут (2.2.13; в 2.2.12 они
// переподключались каждые ~25 с впустую).
var whitelistMode atomic.Bool

// setWhitelistMode — команда приложения; возвращает true, если состояние сменилось.
func setWhitelistMode(on bool) bool {
	if whitelistMode.Swap(on) == on {
		return false
	}
	if on {
		log.Printf("[МАРШРУТ] Белые списки: прямой путь до сервера закрыт — прямые потоки выключены до их снятия, работаю через VK")
	} else {
		log.Printf("[МАРШРУТ] Белые списки сняты: снова пробую сервер напрямую")
	}
	return true
}

// waitWhitelistOff ждёт снятия белых списков; false — контекст завершён.
func waitWhitelistOff(ctx context.Context) bool {
	for whitelistMode.Load() {
		select {
		case <-ctx.Done():
			return false
		case <-time.After(time.Second):
		}
	}
	return ctx.Err() == nil
}

// sessionUntilWhitelist — контекст сессии, который завершается, когда включили белые списки.
func sessionUntilWhitelist(ctx context.Context) (context.Context, context.CancelFunc) {
	sctx, cancel := context.WithCancel(ctx)
	viaAWG := directViaAWG.Load()
	go func() {
		t := time.NewTicker(time.Second)
		defer t.Stop()
		for {
			select {
			case <-sctx.Done():
				return
			case <-t.C:
				if whitelistMode.Load() || directViaAWG.Load() != viaAWG {
					cancel()
					return
				}
			}
		}
	}()
	return sctx, cancel
}

func directWorkerLoop(ctx context.Context, tp *TurnParams, peer *net.UDPAddr, d *Dispatcher,
	id int, deviceID, password string, stats *Stats) {
	fails := 0
	for ctx.Err() == nil {
		if whitelistMode.Load() {
			fails = 0
			if !waitWhitelistOff(ctx) {
				return
			}
		}
		started := time.Now()
		viaAWG := directViaAWG.Load()
		sctx, cancel := sessionUntilWhitelist(ctx)
		_, err := RunSession(sctx, tp, peer, d, "", false, nil, id, &Credentials{},
			deviceID, password, stats, nil, 0)
		cancel()
		if ctx.Err() != nil {
			return
		}
		if whitelistMode.Load() {
			continue
		}
		if waitTransportFlip(ctx, viaAWG) {
			fails = 0
			continue
		}
		if time.Since(started) > time.Minute {
			fails = 0
		}
		if err != nil && fails == 0 && id == directWorkerBase+1 {
			log.Printf("[МАРШРУТ] Прямой поток к серверу не поднялся: %v", err)
		}
		delay := directRetryDelay(fails)
		fails++
		select {
		case <-time.After(delay):
		case <-ctx.Done():
			return
		}
		if !waitNetChangeSettled(ctx) {
			return
		}
	}
}

// directSilent — поток отправил данные или keepalive и молчит дольше directSilentSwitch.
func directSilent(w *WorkerSlot, now time.Time) bool {
	l := w.Live
	if l == nil {
		return false
	}
	oldest := l.txUnanswered.Load()
	if ka := l.unansweredSince.Load(); ka != 0 && (oldest == 0 || ka < oldest) {
		oldest = ka
	}
	return oldest != 0 && now.UnixMilli()-oldest >= directSilentSwitch.Milliseconds()
}

// directHealthy — поток уже отвечал на keepalive и сейчас не молчит.
func directHealthy(w *WorkerSlot, now time.Time) bool {
	return w.Live != nil && w.Live.pongs.Load() > 0 && !w.Slow.Load() && !directSilent(w, now)
}

// pathRTTNow — медиана последних замеров пинга живых потоков пути, 0 — нет данных.
func pathRTTNow(ws []*WorkerSlot, now time.Time) time.Duration {
	var v []int64
	for _, w := range ws {
		if directHealthy(w, now) {
			if us := w.Live.rttUs.Load(); us > 0 {
				v = append(v, us)
			}
		}
	}
	if len(v) == 0 {
		return 0
	}
	sort.Slice(v, func(i, j int) bool { return v[i] < v[j] })
	return time.Duration(v[len(v)/2]) * time.Microsecond
}

// rttWindow — замеры пинга пути за routeRTTWindow; min — пинг пути.
type rttWindow struct {
	at []time.Time
	v  []time.Duration
}

func (w *rttWindow) add(now time.Time, v time.Duration) {
	if v > 0 {
		w.at = append(w.at, now)
		w.v = append(w.v, v)
	}
	i := 0
	for i < len(w.at) && now.Sub(w.at[i]) > routeRTTWindow {
		i++
	}
	w.at, w.v = w.at[i:], w.v[i:]
}

func (w *rttWindow) min() time.Duration {
	var m time.Duration
	for _, v := range w.v {
		if m == 0 || v < m {
			m = v
		}
	}
	return m
}

func (w *rttWindow) reset() { w.at, w.v = nil, nil }

type directRoute struct {
	d            *Dispatcher
	fails        int       // неудач прямого пути подряд
	holdUntil    time.Time // до этого момента на прямой путь не возвращаемся
	healthySince time.Time
	directSince  time.Time
	directRTT    rttWindow
	vkRTT        rttWindow
	slowSince    time.Time // прямой путь заметно медленнее VK с этого момента
	// down — счётчик принятых байт (Stats.TotalBytesDown); nil — без учёта скорости.
	down      func() int64
	rateAt    time.Time
	rateBytes int64
	rateBps   int64
	// Смена оболочки прямого пути (RTP ↔ AmneziaWG), когда он молчит.
	deadSince time.Time
	flips     int
	// Проверка, не ожил ли голый RTP, пока трафик идёт через AmneziaWG.
	awgSince   time.Time
	rtpProbes  int
	probingRTP bool
}

func newDirectRoute(d *Dispatcher) *directRoute { return &directRoute{d: d} }

// noteRate — скорость приёма за последние ~5 с, бит/с.
func (r *directRoute) noteRate(now time.Time) {
	if r.down == nil {
		return
	}
	b := r.down()
	if r.rateAt.IsZero() {
		r.rateAt, r.rateBytes = now, b
		return
	}
	if dt := now.Sub(r.rateAt); dt >= 5*time.Second {
		r.rateBps = (b - r.rateBytes) * 8 * int64(time.Second) / int64(dt)
		r.rateAt, r.rateBytes = now, b
	}
}

func (r *directRoute) run(ctx context.Context) {
	t := time.NewTicker(directRouteTick)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-t.C:
			r.step(now)
		}
	}
}

// step — одно решение переключателя (вынесено для тестов).
func (r *directRoute) step(now time.Time) {
	direct, vk, useDirect := r.d.routeSnapshot()
	if whitelistMode.Load() {
		// Белые списки: только VK, без штрафа прямому пути — после снятия вернёмся сразу.
		if useDirect {
			r.d.SetRoute(false)
		}
		r.fails, r.holdUntil = 0, time.Time{}
		r.healthySince, r.slowSince = time.Time{}, time.Time{}
		r.directRTT.reset()
		r.deadSince, r.flips = time.Time{}, 0
		return
	}
	vkCount := len(vk)
	healthy, silent := 0, 0
	for _, w := range direct {
		if directHealthy(w, now) {
			healthy++
		}
		if directSilent(w, now) {
			silent++
		}
	}
	r.noteRate(now)
	r.stepTransport(now, healthy)
	r.directRTT.add(now, pathRTTNow(direct, now))
	r.vkRTT.add(now, pathRTTNow(vk, now))
	dRTT, vRTT := r.directRTT.min(), r.vkRTT.min()
	if useDirect {
		if len(direct) == 0 || silent == len(direct) {
			reason := fmt.Sprintf("прямой путь до сервера не отвечает %.1f с", directSilentSwitch.Seconds())
			if len(direct) == 0 {
				reason = "прямые потоки оборвались"
			}
			r.toVK(now, reason, vkCount)
			return
		}
		slower := dRTT > 0 && vRTT > 0 && dRTT > vRTT+directRTTSlackDown && r.rateBps < directBusyBps
		if !slower {
			r.slowSince = time.Time{}
		} else if r.slowSince.IsZero() {
			r.slowSince = now
		} else if now.Sub(r.slowSince) >= directSlowFor {
			r.toVK(now, fmt.Sprintf("прямой путь медленнее (пинг %d мс, через VK %d мс)",
				dRTT.Milliseconds(), vRTT.Milliseconds()), vkCount)
			return
		}
		if now.Sub(r.directSince) >= directStableReset {
			r.fails = 0
		}
		return
	}
	if now.Before(r.holdUntil) || len(direct) == 0 || healthy*2 < len(direct) ||
		(vRTT > 0 && (dRTT == 0 || dRTT > vRTT+directRTTSlackUp)) {
		r.healthySince = time.Time{}
		return
	}
	if r.healthySince.IsZero() {
		r.healthySince = now
	}
	need := directFirstUp
	if r.fails > 0 {
		need = 15 * time.Second
	}
	if now.Sub(r.healthySince) < need {
		return
	}
	if r.d.SetRoute(true) {
		r.directSince = now
		r.slowSince = time.Time{}
		vkNote := ""
		if vRTT > 0 {
			vkNote = fmt.Sprintf(", через VK %d мс", vRTT.Milliseconds())
		}
		log.Printf("[МАРШРУТ] Напрямую до сервера (%d потоков, пинг %d мс%s) — VK в запасе",
			healthy, dRTT.Milliseconds(), vkNote)
	}
}

// rtpProbeWait — сколько AmneziaWG работает до проверки голого RTP: 1 ч, 2, 4, 8.
func rtpProbeWait(probes int) time.Duration {
	return time.Hour << min(probes, 3)
}

// stepTransport: прямой путь долго без ответа — пробуем другую оболочку.
// Через AmneziaWG изредка проверяем, не ожил ли голый RTP (смена сети и так
// перезапускает клиент и начинает с RTP).
func (r *directRoute) stepTransport(now time.Time, healthy int) {
	if awgOffer.Load() == nil {
		r.deadSince = time.Time{}
		return
	}
	if healthy > 0 {
		r.deadSince = time.Time{}
		if !directViaAWG.Load() {
			r.probingRTP, r.awgSince = false, time.Time{}
		} else if r.awgSince.IsZero() {
			r.awgSince = now
		} else if now.Sub(r.awgSince) >= rtpProbeWait(r.rtpProbes) {
			r.awgSince = time.Time{}
			r.rtpProbes++
			r.probingRTP = true
			directViaAWG.Store(false)
			r.directRTT.reset()
			log.Printf("[МАРШРУТ] Проверяю обычный прямой путь")
		}
		return
	}
	if r.deadSince.IsZero() {
		r.deadSince = now
		return
	}
	wait := awgFlipWait(r.flips)
	if r.probingRTP {
		wait = awgFlipWait(0) // проверка не удалась — назад без удлинённой паузы
	}
	if now.Sub(r.deadSince) < wait {
		return
	}
	r.deadSince, r.awgSince = time.Time{}, time.Time{}
	if r.probingRTP {
		r.probingRTP = false
	} else {
		r.flips++
	}
	viaAWG := !directViaAWG.Load()
	directViaAWG.Store(viaAWG)
	r.directRTT.reset()
	name := "обычный прямой путь"
	if viaAWG {
		name = "прямой путь через AmneziaWG"
	}
	log.Printf("[МАРШРУТ] Прямой путь не отвечает — пробую %s", name)
}

func (r *directRoute) toVK(now time.Time, reason string, vkCount int) {
	if !r.d.SetRoute(false) {
		return
	}
	r.fails++
	hold := directHold(r.fails)
	r.holdUntil = now.Add(hold)
	r.healthySince = time.Time{}
	r.slowSince = time.Time{}
	// Замеры прямого пути под нагрузкой и до неудачи — не в счёт при возврате.
	r.directRTT.reset()
	log.Printf("[МАРШРУТ] Через VK (%d потоков): %s. Снова попробую напрямую через %d с",
		vkCount, reason, int(hold.Seconds()))
}

// SetRoute выбирает маршрут: true — прямые потоки, false — потоки VK.
// Возвращает true, если выбор изменился.
var routeDirect atomic.Bool // копия useDirect для команд из stdin

func (d *Dispatcher) SetRoute(direct bool) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.useDirect == direct {
		return false
	}
	d.useDirect = direct
	routeDirect.Store(direct)
	d.rebuildLocked()
	return true
}

// routeSnapshot — прямые потоки, потоки VK и выбранный маршрут.
func (d *Dispatcher) routeSnapshot() ([]*WorkerSlot, []*WorkerSlot, bool) {
	d.mu.Lock()
	defer d.mu.Unlock()
	return append([]*WorkerSlot(nil), d.directSlots...), append([]*WorkerSlot(nil), d.vkSlots...), d.useDirect
}

// rebuildLocked собирает d.workers из потоков выбранного маршрута; если у
// маршрута нет ни одного потока — берёт другой. Под d.mu.
func (d *Dispatcher) rebuildLocked() {
	direct := d.useDirect && len(d.directSlots) > 0
	if !direct && len(d.vkSlots) == 0 && len(d.directSlots) > 0 {
		direct = true
	}
	active := d.vkSlots
	if direct {
		active = d.directSlots
	}
	d.workers = append([]*WorkerSlot(nil), active...)
	var slow int32
	for _, w := range d.workers {
		if w.Slow.Load() {
			slow++
		}
	}
	d.slowCount.Store(slow)
	setStandby(d.vkSlots, direct)
	setStandby(d.directSlots, !direct)
	if d.rrIndex >= len(d.workers) {
		d.rrIndex = 0
	}
	d.rrCount = 0
	d.activeDirect = direct
}

func setStandby(ws []*WorkerSlot, standby bool) {
	for _, w := range ws {
		if w.Standby.Swap(standby) != standby {
			w.kick.Store(true)
		}
	}
}

func removeSlot(ws []*WorkerSlot, s *WorkerSlot) []*WorkerSlot {
	for i, w := range ws {
		if w == s {
			return append(ws[:i:i], ws[i+1:]...)
		}
	}
	return ws
}
