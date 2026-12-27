package main

import (
	"context"
	"log"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

var pktPool = sync.Pool{
	New: func() interface{} {
		return make([]byte, 2048)
	},
}

func getPktBuf(size int) []byte {
	b := pktPool.Get().([]byte)
	if cap(b) < size {
		b = make([]byte, size)
	}
	return b[:size]
}

func putPktBuf(b []byte) {
	if cap(b) < 2048 {
		return
	}
	pktPool.Put(b[:cap(b)])
}

const (
	// returnChBuf — глубина канала пакетов, готовых к записи в TUN. При RTT
	// ~50-60мс и целевой скорости 70-80 Мбит/с BDP ≈ 440-600КБ; при MTU~1300
	// это ~340-460 пакетов. 384 слота были впритык к этому потолку, отсюда
	// запас до 512 (тот же порядок, что использует референсный клиент).
	returnChBuf = 512
	prioBuf     = 32

	// maxDwellMS — сколько максимум миллисекунд подряд пакеты одного клиента
	// идут через один и тот же worker, даже если chunk по счётчику ещё не
	// закончился. Подстраховка на случай, если конкретный relay начал тормозить:
	// не ждём весь chunk, переключаемся раньше.
	maxDwellMS = 15

	// prioThreshold — пакеты размером до этого числа байт (в первую очередь
	// TCP ACK) идут через отдельный приоритетный канал (PrioCh) каждого
	// worker'а, минуя обычную chunk-очередь. Иначе ACK может застрять за
	// большим chunk'ом данных на медленном relay, и рост TCP-окна тормозится.
	prioThreshold = 128
)

// chunkSizeFor — сколько подряд пакетов такого размера отправлять в один
// worker, прежде чем переключиться на следующий.
//
// Зачем вообще chunk, а не round-robin по одному пакету: при round-robin
// каждый пакет летит через разный TURN relay с разным latency, что даёт
// reorder на другой стороне. TCP внутри туннеля интерпретирует reorder как
// потери → cwnd collapse → скорость single-flow падает до считанных KB/s.
//
// Почему размер зависит от размера пакета: крупные пакеты (объёмные данные)
// разумно группировать покрупнее — меньше переключений relay на мегабайт
// трафика. Мелкие пакеты (ACK, keepalive) — быстро переключать или вовсе
// уводить в приоритетный канал (см. prioThreshold), чтобы не накапливать
// задержку на управляющем трафике.
func chunkSizeFor(pktSize int) int {
	switch {
	case pktSize > 1100:
		return 64
	case pktSize >= 701:
		return 24
	case pktSize >= 301:
		return 8
	case pktSize >= 101:
		return 3
	default:
		return 1
	}
}

type WorkerSlot struct {
	ID     int
	SendCh chan []byte
	PrioCh chan []byte
	// Slow — поток в карантине (не отвечает на keepalive, см. liveness.go):
	// пакеты идут мимо него, пока он не ответит. Меняется через Dispatcher.SetSlow.
	Slow atomic.Bool
	// Live — проверка живости потока: пинг и время без ответа для журнала.
	Live *sessionLiveness
	// pace — темп потока (pace.go); только под Dispatcher.mu.
	pace *paceBucket
	// Direct — прямой поток к серверу без VK (2.2.9, direct_route.go).
	Direct bool
	// Standby — поток в запасе: трафик идёт по потокам другого маршрута, а этот
	// только держит связь (keepalive с меткой карантина — сервер не шлёт по нему данные).
	Standby atomic.Bool
	// kick — роль потока сменилась: послать keepalive сразу, не ждать расписания.
	kick atomic.Bool
}

type Dispatcher struct {
	localConn     net.PacketConn
	tunFile       *os.File // не nil в -mode rawtun: сырые IP-пакеты вместо локального WG-loopback
	tun           atomic.Pointer[os.File] // действующий TUN; tunFile — только признак режима
	ready         chan struct{}
	clientAddr    atomic.Pointer[net.Addr]
	pinner        flowPinner  // мелкие UDP-потоки → один воркер (только rawtun), см. flow_pin.go
	quic          quicBlocker // 2.2.7: QUIC → TCP в rawtun, см. quic_block.go
	mu            sync.Mutex
	workers       []*WorkerSlot // потоки текущего маршрута (см. rebuildLocked)
	vkSlots       []*WorkerSlot // потоки через VK
	directSlots   []*WorkerSlot // прямые потоки к серверу (2.2.9)
	useDirect     bool          // маршрут «напрямую» выбран (direct_route.go)
	activeDirect  bool          // в d.workers сейчас прямые потоки
	rrIndex       int
	rrCount       int   // сколько пакетов отправлено в текущий worker в рамках текущего chunk'а
	lastPktTime   int64 // unix millis последнего пакета — для сброса chunk'а после паузы
	chunkStartTs  int64 // unix millis начала текущего chunk'а — для maxDwellMS
	ReturnCh      chan []byte
	ctx           context.Context
	cancel        context.CancelFunc
	wg            sync.WaitGroup
	stats         *Stats
	firstPktUp    uint32
	firstPktDown  uint32
	firstReadErr  uint32
	firstWriteErr uint32

	// Диагностика TUN-пути (rawtun): сколько пакетов реально прочитано из TUN,
	// сколько ушло в воркеры (SendCh/PrioCh) и сколько молча дропнуто из-за
	// перегрузки всех воркеров (строка ~358, putPktBuf без лога). Нужны, чтобы
	// отличить "трафик из TUN не читается вообще" от "читается, но дропается
	// из-за перегруженных воркеров" — оба выглядят одинаково снаружи (сервер
	// не видит пакетов от клиента), но чинятся по-разному.
	tunReadCount    uint64
	tunSentCount    uint64
	tunDroppedCount uint64

	// api — стек для запросов приложения к API сервера через туннель (rawtun).
	api atomic.Pointer[apiTunnel]

	// slowCount — сколько потоков сейчас в карантине.
	slowCount atomic.Int32

	// Темп потоков (pace.go), под mu.
	paceLogAt int64
	paceCuts  int

	copies     copyBudget // копии мелких пакетов (small_dup.go), под mu
	dataCopies copyBudget // копии пакетов с данными, под mu
	callCopies copyBudget // копии пакетов звонков, под mu
}

// SetSlow переводит поток в карантин и обратно. Возвращает true, если
// состояние изменилось.
func (d *Dispatcher) SetSlow(w *WorkerSlot, slow bool) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	if w.Slow.Load() == slow {
		return false
	}
	w.Slow.Store(slow)
	registered := false
	for _, x := range d.workers {
		if x == w {
			registered = true
			break
		}
	}
	if registered {
		if slow {
			n := int(d.slowCount.Add(1))
			// 2.2.21: почти все потоки разом замолчали — скорее всего сменилась
			// сота. Проверяем все потоки сразу и мёртвые снимаем через 7 с.
			if total := len(d.workers); total >= massSilenceMin && float64(n) >= massSilenceShare*float64(total) &&
				!lowPowerMode.Load() && triggerFastCheck(time.Now()) {
				log.Printf("[СЕТЬ] Почти все потоки замолчали (%d из %d) — быстрая проверка: мёртвые переподключаю через %d с", n, total, int(fastDeathTimeout.Seconds()))
			}
		} else {
			d.slowCount.Add(-1)
		}
	}
	return true
}

// skipSlow — обходить ли потоки в карантине: только пока есть хоть один здоровый.
// Вызывается под d.mu.
func (d *Dispatcher) skipSlow(nw int) bool {
	n := int(d.slowCount.Load())
	return n > 0 && n < nw
}

// healthyFrom — первый поток не в карантине, начиная с idx (под d.mu).
func (d *Dispatcher) healthyFrom(idx, nw int, skip bool) int {
	if !skip {
		return idx
	}
	for i := 0; i < nw; i++ {
		j := (idx + i) % nw
		if !d.workers[j].Slow.Load() {
			return j
		}
	}
	return idx
}

// AttachAPI включает разбор ответов для стека api_tunnel.go.
func (d *Dispatcher) AttachAPI(t *apiTunnel) { d.api.Store(t) }

// injectUp отправляет в туннель пакет, рождённый внутри клиента (стек API),
// так же, как пакет из TUN. При перегрузке всех воркеров пакет теряется —
// TCP стека повторит его сам.
func (d *Dispatcher) injectUp(b []byte) {
	pkt := getPktBuf(len(b))
	copy(pkt, b)
	d.mu.Lock()
	defer d.mu.Unlock()
	nw := len(d.workers)
	skip := d.skipSlow(nw)
	for i := 0; i < nw; i++ {
		w := d.workers[(d.rrIndex+i)%nw]
		if skip && w.Slow.Load() {
			continue
		}
		select {
		case w.SendCh <- pkt:
			d.stats.TotalBytesUp.Add(int64(len(b)))
			return
		default:
		}
	}
	putPktBuf(pkt)
}

func NewDispatcher(ctx context.Context, localConn net.PacketConn, stats *Stats) *Dispatcher {
	dctx, dcancel := context.WithCancel(ctx)
	ready := make(chan struct{})
	close(ready) // localConn уже доступен — читаем/пишем сразу, как и раньше
	d := &Dispatcher{
		localConn: localConn,
		ready:     ready,
		ReturnCh:  make(chan []byte, returnChBuf),
		ctx:       dctx,
		cancel:    dcancel,
		stats:     stats,
	}

	activeDispatcher.Store(d)
	d.wg.Add(2)
	go d.readLoop()
	go d.writeLoop()
	return d
}

// NewDispatcherPendingTUN — вариант для -mode rawtun: TUN-fd ещё не получен
// от Android на момент старта воркеров (Android поднимает TUN только ПОСЛЕ
// того, как сервер назначит IP/DNS/MTU через RAWCONF — см. protocol.go
// RequestRawConfig). Горутины readLoop/writeLoop стартуют сразу, но ждут
// AttachTUN() прежде чем начать реальный ввод-вывод.
func NewDispatcherPendingTUN(ctx context.Context, stats *Stats) *Dispatcher {
	dctx, dcancel := context.WithCancel(ctx)
	d := &Dispatcher{
		ready:    make(chan struct{}),
		ReturnCh: make(chan []byte, returnChBuf),
		ctx:      dctx,
		cancel:   dcancel,
		stats:    stats,
	}
	d.quic.on = quicBlockFromEnv()

	activeDispatcher.Store(d)
	d.wg.Add(2)
	go d.readLoop()
	go d.writeLoop()
	return d
}

// AttachTUN подключает полученный от Android TUN-fd к уже запущенному
// диспетчеру и снимает блокировку с readLoop/writeLoop.
func (d *Dispatcher) AttachTUN(f *os.File) {
	d.tunFile = f
	d.tun.Store(f)
	close(d.ready)
}

// SwapTUN переводит чтение и запись на новый TUN (2.2.58: список обхода изменён),
// потоки к серверу не трогает. Старое чтение завершится само: на ошибке или после
// последнего пакета.
func (d *Dispatcher) SwapTUN(f *os.File) {
	if d.ctx.Err() != nil {
		f.Close()
		return
	}
	old := d.tun.Swap(f)
	d.wg.Add(1)
	go d.readLoop()
	if old != nil {
		old.Close()
	}
}

func (d *Dispatcher) Shutdown() {
	d.cancel()
	done := make(chan struct{})
	go func() { d.wg.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		// A blocking read on the TUN fd does not see the cancel.
		log.Println("[ДИСП] Чтение TUN не завершилось за 2 с — выхожу без него")
	}
}

func (d *Dispatcher) Register(w *WorkerSlot) {
	d.mu.Lock()
	var count int
	if w.Direct {
		d.directSlots = append(d.directSlots, w)
		count = len(d.directSlots)
	} else {
		d.vkSlots = append(d.vkSlots, w)
		count = len(d.vkSlots)
	}
	d.rebuildLocked()
	d.mu.Unlock()
	if w.Direct {
		log.Printf("[МАРШРУТ] Прямой поток #%d к серверу готов (всего прямых: %d)", w.ID, count)
		return
	}
	log.Printf("[ДИСП] Воркер #%d зарегистрирован (всего: %d)", w.ID, count)
}

func (d *Dispatcher) Unregister(slot *WorkerSlot) {
	d.mu.Lock()
	if slot.Direct {
		d.directSlots = removeSlot(d.directSlots, slot)
	} else {
		d.vkSlots = removeSlot(d.vkSlots, slot)
	}
	d.rebuildLocked()
	remaining := len(d.vkSlots)
	if slot.Direct {
		remaining = len(d.directSlots)
	}
	d.mu.Unlock()
	if slot.Direct {
		log.Printf("[МАРШРУТ] Прямой поток #%d отключён (осталось прямых: %d)", slot.ID, remaining)
		return
	}
	log.Printf("[ДИСП] Воркер #%d отключён (осталось: %d)", slot.ID, remaining)
}

// readLoop читает пакеты (из локального WG-loopback или TUN) и распределяет
// по workers адаптивными chunk'ами.
//
// Логика: отправляем chunkSizeFor(размер) подряд пакетов в один worker, потом
// переходим к следующему. Если текущий worker перегружен (канал полный) —
// немедленно ищем свободный worker и начинаем новый chunk на нём. Маленькие
// пакеты (вероятно ACK, см. prioThreshold) уходят через отдельный
// приоритетный канал, минуя очередь данных. maxDwellMS — предохранитель:
// если текущий relay начал тормозить, не ждём весь chunk целиком. Это
// гарантирует:
//   - В рамках chunk пакеты идут через один TURN relay → in-order delivery
//   - Между chunks — разные relay → максимальная агрегатная скорость
//   - ACK не застревают за большими chunk'ами данных на медленном relay
//   - Нет блокировки, нет буферизации сверх необходимого
func (d *Dispatcher) readLoop() {
	defer d.wg.Done()

	select {
	case <-d.ctx.Done():
		return
	case <-d.ready:
	}
	if d.tunFile != nil {
		rawDiagf("readLoop: разблокирован, начинаю читать из tunFile ")
	}

	tun := d.tun.Load()
	buf := make([]byte, readBufSize)
	for {
		if err := d.ctx.Err(); err != nil || d.tun.Load() != tun {
			return
		}

		var n int
		var addr net.Addr
		var err error
		if d.tunFile != nil {
			n, err = tun.Read(buf)
		} else {
			n, addr, err = d.localConn.ReadFrom(buf)
		}
		if err != nil {
			if d.ctx.Err() != nil || d.tun.Load() != tun {
				return
			}
			if atomic.CompareAndSwapUint32(&d.firstReadErr, 0, 1) {
				src := "localConn"
				if d.tunFile != nil {
					src = "tunFile"
				}
				rawDiagf("readLoop: первая ошибка чтения из %s: %v", src, err)
			}
			time.Sleep(10 * time.Millisecond)
			continue
		}

		if d.tunFile == nil {
			d.clientAddr.Store(&addr)
			noteWgUp(buf[:n], time.Now())
		}
		if d.rejectQUIC(buf[:n], time.Now()) {
			continue
		}
		d.stats.TotalBytesUp.Add(int64(n))

		if d.tunFile != nil {
			smooth.up(buf[:n], time.Now())
			c := atomic.AddUint64(&d.tunReadCount, 1)
			if c%200 == 0 {
				rawDiagf("readLoop: прочитано из TUN=%d отправлено=%d дропнуто=%d",
					c, atomic.LoadUint64(&d.tunSentCount), atomic.LoadUint64(&d.tunDroppedCount))
			}
		}

		if atomic.CompareAndSwapUint32(&d.firstPktUp, 0, 1) {
			if d.tunFile != nil {
				log.Printf("[ДИСП] [ДЕБАГ] Получен ПЕРВЫЙ пакет от TUN (%d байт)", n)
			} else {
				log.Printf("[ДИСП] [ДЕБАГ] Получен ПЕРВЫЙ пакет от локального WireGuard (%d байт) с адреса %s", n, addr.String())
			}
		}

		pkt := getPktBuf(n)
		copy(pkt, buf[:n])
		pktSize := n

		d.mu.Lock()
		nw := len(d.workers)
		if nw == 0 {
			d.mu.Unlock()
			putPktBuf(pkt)
			continue
		}

		nowNano := time.Now().UnixNano()
		now := nowNano / int64(time.Millisecond)
		d.maybeLogPace(nowNano)
		lastTime := d.lastPktTime
		d.lastPktTime = now
		if lastTime > 0 && now-lastTime > 10 {
			// Была пауза >10мс — предыдущий chunk уже не даёт выгоды от
			// affinity, начинаем новый на потоке с наибольшим запасом.
			d.rrIndex = d.bestWorker(d.rrIndex+1, nw, d.skipSlow(nw), nowNano)
			d.rrCount = 0
			d.chunkStartTs = now
		}

		// rawtun: мелкий UDP (игры, голос, DNS) держим на одном воркере,
		// чтобы пакеты одного потока не перемешивались между relay.
		skip := d.skipSlow(nw)
		// 2.2.6: SYN и DNS — сразу по двум потокам с лучшим пингом (setup_dup.go).
		if d.tunFile != nil && isSetupPacket(pkt) && d.sendSetup(pkt, skip) {
			atomic.AddUint64(&d.tunSentCount, 1)
			d.mu.Unlock()
			continue
		}
		// 2.2.49: короткий запрос или подтверждение — копия по второму потоку (small_dup.go).
		if d.tunFile != nil && (isSmallTCP(pkt) || hasTCPData(pkt)) {
			d.sendCopy(pkt, skip, time.Unix(0, nowNano))
		} else if d.tunFile != nil && isUDP(pkt) {
			d.sendCallCopy(pkt, d.callWorker(pkt, skip), skip, time.Unix(0, nowNano))
		}
		if d.tunFile != nil && d.pinner.send(d.workers, pkt, now, skip) {
			atomic.AddUint64(&d.tunSentCount, 1)
			d.mu.Unlock()
			continue
		}

		// Маленькие пакеты (вероятно ACK) — отдельный приоритетный канал с
		// фолбэком на любой другой worker, чтобы не застревать за большим
		// chunk'ом данных на текущем relay.
		if pktSize <= prioThreshold {
			idx := d.healthyFrom(d.rrIndex%nw, nw, skip)
			sentPrio := false
			select {
			case d.workers[idx].PrioCh <- pkt:
				sentPrio = true
			default:
				for i := 1; i < nw; i++ {
					alt := (idx + i) % nw
					if skip && d.workers[alt].Slow.Load() {
						continue
					}
					select {
					case d.workers[alt].PrioCh <- pkt:
						sentPrio = true
					default:
					}
					if sentPrio {
						break
					}
				}
			}
			if sentPrio {
				if d.tunFile != nil {
					atomic.AddUint64(&d.tunSentCount, 1)
				}
				d.mu.Unlock()
				continue
			}
			// Все приоритетные каналы заняты — падаем в обычную очередь ниже.
		}

		chunk := chunkSizeFor(pktSize)

		if d.chunkStartTs == 0 {
			d.chunkStartTs = now
		} else if now-d.chunkStartTs >= maxDwellMS {
			// Текущий relay слишком долго держит chunk — переключаемся,
			// не дожидаясь конца chunk'а по счётчику.
			d.rrIndex = d.bestWorker(d.rrIndex+1, nw, skip, nowNano)
			d.rrCount = 0
			d.chunkStartTs = now
		}

		sent := false
		idx := d.healthyFrom(d.rrIndex%nw, nw, skip)
		if idx != d.rrIndex%nw {
			// Текущий поток в карантине — новый chunk на здоровом.
			d.rrIndex = idx
			d.rrCount = 0
			d.chunkStartTs = now
		}

		// 2.2.4: chunk не обрывается досрочно по темпу — в 2.2.3 это дробило
		// загрузку на пачки по ~16 КБ через relay с разным пингом (130–800 мс),
		// пакеты перемешивались и TCP тормозил. Темп влияет только на выбор
		// потока для следующего chunk'а.
		d.paceOf(d.workers[idx], nowNano)

		// Пробуем текущий worker (chunk affinity)
		w := d.workers[idx]
		select {
		case w.SendCh <- pkt:
			sent = true
			w.pace.take(pktSize)
			d.rrCount++
			if d.rrCount >= chunk {
				d.rrIndex = d.bestWorker(idx+1, nw, skip, nowNano)
				d.rrCount = 0
				d.chunkStartTs = now
			}
		default:
			if w.pace.congest() {
				d.paceCuts++
			}
			// Текущий worker перегружен — ищем свободный, начинаем новый chunk
			for i := 1; i < nw; i++ {
				altIdx := (idx + i) % nw
				if skip && d.workers[altIdx].Slow.Load() {
					continue
				}
				select {
				case d.workers[altIdx].SendCh <- pkt:
					sent = true
					d.paceOf(d.workers[altIdx], nowNano).take(pktSize)
					d.rrIndex = altIdx
					d.rrCount = 1 // первый пакет нового chunk'а уже отправлен
					d.chunkStartTs = now
				default:
				}
				if sent {
					break
				}
			}
		}

		if sent {
			if d.tunFile != nil {
				atomic.AddUint64(&d.tunSentCount, 1)
			}
		} else {
			// Все workers перегружены — сдвигаем указатель, пакет дропается
			d.rrIndex = (idx + 1) % nw
			d.rrCount = 0
			putPktBuf(pkt)
			if d.tunFile != nil {
				c := atomic.AddUint64(&d.tunDroppedCount, 1)
				if c == 1 || c%50 == 0 {
					rawDiagf("readLoop: пакет из TUN ДРОПНУТ — все воркеры перегружены (дропнуто всего=%d)", c)
				}
			}
		}
		d.mu.Unlock()
	}
}

func (d *Dispatcher) writeLoop() {
	defer d.wg.Done()

	select {
	case <-d.ctx.Done():
		return
	case <-d.ready:
	}

	for {
		select {
		case <-d.ctx.Done():
			return
		case pkt := <-d.ReturnCh:
			if api := d.api.Load(); api != nil && api.owns(pkt) {
				api.deliver(pkt)
				d.stats.TotalBytesDown.Add(int64(len(pkt)))
				putPktBuf(pkt)
				continue
			}
			if d.tunFile != nil {
				smooth.down(pkt, time.Now())
				if atomic.CompareAndSwapUint32(&d.firstPktDown, 0, 1) {
					log.Printf("[ДИСП] [ДЕБАГ] Отправляем ПЕРВЫЙ пакет обратно в TUN (%d байт)", len(pkt))
				}
				if _, err := d.tun.Load().Write(pkt); err != nil {
					if d.ctx.Err() != nil {
						putPktBuf(pkt)
						return
					}
					if atomic.CompareAndSwapUint32(&d.firstWriteErr, 0, 1) {
						rawDiagf("writeLoop: первая ошибка записи в tunFile: %v", err)
					}
				}
				d.stats.TotalBytesDown.Add(int64(len(pkt)))
				putPktBuf(pkt)
				continue
			}

			addrPtr := d.clientAddr.Load()
			if addrPtr == nil {
				putPktBuf(pkt)
				continue
			}
			addr := *addrPtr
			noteWgDown(pkt, time.Now())
			if atomic.CompareAndSwapUint32(&d.firstPktDown, 0, 1) {
				log.Printf("[ДИСП] [ДЕБАГ] Отправляем ПЕРВЫЙ пакет обратно локальному WireGuard (%d байт) на адрес %s", len(pkt), addr.String())
			}
			if _, err := d.localConn.WriteTo(pkt, addr); err != nil {
				if d.ctx.Err() != nil {
					putPktBuf(pkt)
					return
				}
			}
			d.stats.TotalBytesDown.Add(int64(len(pkt)))
			putPktBuf(pkt)
		}
	}
}
