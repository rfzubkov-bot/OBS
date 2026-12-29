package main

// Проверка живости потока (воркера) и расписание keepalive.
//
// Туннель — пучок потоков через разные relay VK, трафик раскидывается по
// ним по очереди. Поток может тихо умереть: VK закрыл allocation, сменилась
// сеть, отвалился NAT. Раньше клиент этого не замечал и продолжал слать в
// мёртвый поток его долю трафика — часть сайтов висела до переподключения.
//
// Сервер отвечает на каждый keepalive одним байтом 0xFF
// (server/connections.go, answerKeepalive). Если ответ хоть раз пришёл,
// сервер это умеет, и долгая тишина (ни данных, ни ответов) означает, что
// поток мёртв: снимаем его и переподключаем, остальные работают дальше.
// Со старым сервером ответов нет вовсе — проверка не включается.
//
// Экран выключен (приложение присылает SCREEN_OFF): keepalive реже, чтобы
// радио спало, и порог смерти длиннее. Включение экрана и выход процесса из
// заморозки (Doze, сон устройства) — сразу keepalive и короткое окно на
// ответ: живой поток отвечает за доли секунды, мёртвый снимается быстро,
// а время, пока процесс стоял, тишиной не считается.

import (
	"sync/atomic"
	"time"
)

const (
	livenessTick = time.Second

	// Экран включён: keepalive раз в 5 с, смерть — 15 с тишины.
	keepaliveInterval = 5 * time.Second
	livenessTimeout   = 15 * time.Second

	// Экран выключен: keepalive раз в 20 с, смерть — 60 с тишины. NAT
	// операторов и TURN-разрешения (300 с) это переживают; сервер
	// закрывает простаивающую Raw-сессию через 90 с — с запасом.
	keepaliveIntervalSleep = 20 * time.Second
	livenessTimeoutSleep   = 60 * time.Second

	// livenessWakeWindow — сколько ждать ответа после пробуждения.
	livenessWakeWindow = 5 * time.Second

	// livenessFreezeGap — если между двумя тиками прошло больше, процесс
	// был заморожен (сон телефона, Doze, заморозка фоновых приложений).
	livenessFreezeGap = 5 * time.Second

	// Карантин: живой поток отвечает на keepalive за доли секунды. Нет ответа
	// 3 с (экран выключен — 6 с) — поток временно не получает трафик, пока не
	// ответит. До признания мёртвым (15/60 с) он иначе съедал свою долю
	// пакетов, и загрузка внутри туннеля замирала на секунды при живом пинге.
	slowAfter      = 3 * time.Second
	slowAfterSleep = 6 * time.Second
	// slowProbeInterval — как часто проверять поток в карантине.
	slowProbeInterval = time.Second
	// keepaliveRetryAfter — повтор проверки без ответа; чуть меньше такта, чтобы
	// дрожание таймера не пропускало такт.
	keepaliveRetryAfter = 900 * time.Millisecond
	// slowExitPongs — сколько ответов подряд нужно, чтобы вернуть поток из
	// карантина. Один поздний ответ на старый keepalive (застрявший в TCP)
	// ещё не значит, что поток ожил: иначе он «мигал» — вернулся и через
	// секунду снова в карантин.
	slowExitPongs = 2

	// Быстрая проверка (2.2.21): смена соты или почти все потоки разом
	// замолчали. Все потоки сразу шлют keepalive, и в течение fastCheckFor
	// поток, молчащий дольше fastDeathTimeout, переподключается — не через
	// 15 с, а через 7 с. После смены вышки старые потоки чаще всего мертвы:
	// UDP-путь через NAT оператора не переживает переход.
	fastDeathTimeout = 7 * time.Second
	fastCheckFor     = 12 * time.Second
	// fastCheckMinGap — не чаще: шквал событий одной смены соты — одна проверка.
	fastCheckMinGap = 10 * time.Second
	// massSilenceShare — доля потоков в карантине, при которой включается
	// быстрая проверка (и не меньше massSilenceMin потоков).
	massSilenceShare = 0.7
	massSilenceMin   = 3

	// 2.2.64 (идея из MRTT): поток шлёт данные, а от сервера по нему ничего не
	// приходит suspectAfter — проверяем его сразу, не дожидаясь такта keepalive
	// (до 5 с). Если в это время соседние потоки отвечают, сеть в порядке и
	// карантин наступает через suspectSlowAfter, а не через slowAfter. Раньше
	// мёртвый поток получал свою долю трафика до 8 с — видео вставало.
	suspectAfter     = 2 * time.Second
	suspectSlowAfter = 1500 * time.Millisecond
)

// lastPongAny — unix ms последнего ответа на keepalive любого потока.
var lastPongAny atomic.Int64

// fastCheckUntil — до какого момента действует быстрая проверка (unix ms);
// fastCheckEpoch растёт с каждым запуском — потоки по нему шлют keepalive сразу.
var (
	fastCheckUntil atomic.Int64
	fastCheckEpoch atomic.Int64
	fastCheckLast  atomic.Int64
)

// triggerFastCheck включает быструю проверку потоков. false — недавно уже включали.
func triggerFastCheck(now time.Time) bool {
	last := fastCheckLast.Load()
	if last != 0 && now.Sub(time.UnixMilli(last)) < fastCheckMinGap {
		return false
	}
	if !fastCheckLast.CompareAndSwap(last, now.UnixMilli()) {
		return false
	}
	fastCheckUntil.Store(now.Add(fastCheckFor).UnixMilli())
	fastCheckEpoch.Add(1)
	return true
}

// fastCheckActive — действует ли быстрая проверка.
func fastCheckActive(now time.Time) bool { return now.UnixMilli() < fastCheckUntil.Load() }

// lowPowerMode — экран выключен (команды SCREEN_OFF/SCREEN_ON из stdin).
var lowPowerMode atomic.Bool

// serverAnswersKeepalive — сервер хоть раз ответил на keepalive (любому
// потоку). Признак общий на весь клиент: один процесс — один сервер. Если
// держать его в каждом потоке отдельно, поток, переподключившийся прямо
// перед падением сервера, не успевал получить первый ответ, проверка для
// него не включалась, и мёртвые потоки висели как живые.
var serverAnswersKeepalive atomic.Bool

type sessionLiveness struct {
	lastRx   atomic.Int64 // unix ms последнего пакета от сервера (данные или ответ)
	pongSeen *atomic.Bool // сервер умеет отвечать на keepalive (общий признак)
	kaSentAt atomic.Int64 // unix ns отправки последнего keepalive, 0 — ответ уже получен
	// unansweredSince — unix ms самого раннего keepalive без ответа, 0 — все отвечены.
	unansweredSince atomic.Int64
	rttUs           atomic.Int64 // последний замер пинга этого потока, мкс
	rttAt           atomic.Int64 // unix ms этого замера
	pongs           atomic.Int64 // сколько ответов на keepalive пришло всего
	// txUnanswered — unix ms первого отправленного пакета, после которого от
	// сервера ничего не пришло; 0 — ответ был. Только прямые потоки (2.2.9).
	txUnanswered atomic.Int64
	// dataTx — unix ms первого пакета, ушедшего после последнего входящего; 0 — ответ был.
	dataTx atomic.Int64
	// rxBytes — сколько байт данных пришло по потоку (2.2.64, скорость на поток в журнале).
	rxBytes atomic.Int64
}

// noteDataTx — пакет ушёл по потоку (любому, не только прямому).
func (l *sessionLiveness) noteDataTx(now time.Time) { l.dataTx.CompareAndSwap(0, now.UnixMilli()) }

// suspect — поток шлёт, но не получает дольше suspectAfter.
func (l *sessionLiveness) suspect(now time.Time) bool {
	tx := l.dataTx.Load()
	return tx != 0 && now.Sub(time.UnixMilli(tx)) >= suspectAfter &&
		now.Sub(time.UnixMilli(l.lastRx.Load())) >= suspectAfter
}

// peersAnswering — другой поток ответил на keepalive недавно (после последнего
// входящего этого потока): сеть жива, молчит именно этот поток.
func (l *sessionLiveness) peersAnswering(now time.Time) bool {
	any := lastPongAny.Load()
	return any > l.lastRx.Load() && now.Sub(time.UnixMilli(any)) < suspectAfter
}

// noteTx — пакет ушёл серверу (прямой поток).
func (l *sessionLiveness) noteTx(now time.Time) { l.txUnanswered.CompareAndSwap(0, now.UnixMilli()) }

// noteKeepaliveSent — keepalive ушёл серверу; ответ на него даст замер пинга.
func (l *sessionLiveness) noteKeepaliveSent(now time.Time) {
	l.kaSentAt.Store(now.UnixNano())
	l.unansweredSince.CompareAndSwap(0, now.UnixMilli())
}

// unanswered — сколько поток не отвечает на keepalive (0 — отвечает).
func (l *sessionLiveness) unanswered(now time.Time) time.Duration {
	since := l.unansweredSince.Load()
	if since == 0 {
		return 0
	}
	return now.Sub(time.UnixMilli(since))
}

func newSessionLiveness(now time.Time) *sessionLiveness {
	return newSessionLivenessShared(now, &serverAnswersKeepalive)
}

// newSessionLivenessShared — с явным общим признаком (для тестов).
func newSessionLivenessShared(now time.Time, pongSeen *atomic.Bool) *sessionLiveness {
	l := &sessionLiveness{pongSeen: pongSeen}
	l.lastRx.Store(now.UnixMilli())
	return l
}

// noteRx — пришёл любой пакет от сервера.
func (l *sessionLiveness) noteRx(now time.Time) {
	l.lastRx.Store(now.UnixMilli())
	l.txUnanswered.Store(0)
	l.dataTx.Store(0)
}

// notePong — пришёл ответ на keepalive.
func (l *sessionLiveness) notePong(now time.Time) {
	l.pongSeen.Store(true)
	l.pongs.Add(1)
	l.noteRx(now)
	lastPongAny.Store(now.UnixMilli())
	l.unansweredSince.Store(0)
	if sent := l.kaSentAt.Swap(0); sent > 0 {
		rtt := time.Duration(now.UnixNano() - sent)
		l.rttUs.Store(rtt.Microseconds())
		l.rttAt.Store(now.UnixMilli())
		notePingSample(rtt)
	}
}

// grace оставляет потоку ровно livenessWakeWindow на ответ при текущем
// пороге timeout (если тишина и так короче — ничего не меняет).
func (l *sessionLiveness) grace(now time.Time, timeout time.Duration) {
	floor := now.Add(-(timeout - livenessWakeWindow)).UnixMilli()
	// Пока процесс стоял, ответы прийти не могли — это не повод для карантина.
	l.unansweredSince.Store(0)
	for {
		cur := l.lastRx.Load()
		if cur >= floor || l.lastRx.CompareAndSwap(cur, floor) {
			return
		}
	}
}

// silentFor — сколько поток молчит, и мёртв ли он при пороге timeout.
func (l *sessionLiveness) silentFor(now time.Time, timeout time.Duration) (time.Duration, bool) {
	silent := now.Sub(time.UnixMilli(l.lastRx.Load()))
	return silent, l.pongSeen.Load() && silent > timeout
}

// livenessPlanner решает на каждом тике: слать ли keepalive и не умер ли
// поток. Отдельно от сети, чтобы все переходы проверялись тестами.
type livenessPlanner struct {
	l             *sessionLiveness
	lastTick      time.Time
	nextKeepalive time.Time
	lastKeepalive time.Time
	wasSleeping  bool
	slow          bool
	// fastEpoch — последний увиденный запуск быстрой проверки.
	fastEpoch int64
	// slowPongs — счётчик ответов (sessionLiveness.pongs) на момент входа в
	// карантин или последней проверки без ответа.
	slowPongs int64
}

func newLivenessPlanner(l *sessionLiveness, now time.Time) *livenessPlanner {
	return &livenessPlanner{l: l, lastTick: now, nextKeepalive: now.Add(keepaliveInterval), fastEpoch: fastCheckEpoch.Load()}
}

type livenessStep struct {
	sendKeepalive bool
	dead          bool
	silent        time.Duration
	woke          bool // процесс вышел из заморозки или включился экран
	// slow — поток не отвечает на keepalive дольше slowAfter: в карантин,
	// пока не ответит (см. Dispatcher.SetSlow).
	slow       bool
	unanswered time.Duration
}

// step — один тик. Время берётся по настенным часам, как и lastRx: они
// идут и во время сна устройства, поэтому провал виден и при заморозке
// процесса, и при suspend.
func (p *livenessPlanner) step(now time.Time, sleeping bool) livenessStep {
	timeout, interval, slowLimit := livenessTimeout, keepaliveInterval, slowAfter
	if sleeping {
		timeout, interval, slowLimit = livenessTimeoutSleep, keepaliveIntervalSleep, slowAfterSleep
	}

	var st livenessStep
	froze := now.Sub(p.lastTick) > livenessFreezeGap
	screenOn := p.wasSleeping && !sleeping
	p.lastTick = now
	p.wasSleeping = sleeping

	if froze || screenOn {
		// Пока процесс стоял или радио спало, ответы прийти не могли —
		// это не смерть потока. Проверяем сразу и коротко.
		p.l.grace(now, timeout)
		p.nextKeepalive = now
		st.woke = true
	}
	// Быстрая проверка (смена соты, массовая тишина): keepalive сразу и
	// короткий порог смерти. Только с включённым экраном — во сне радио
	// и так спит, а порог 60 с там нужен.
	if !sleeping {
		if e := fastCheckEpoch.Load(); e != p.fastEpoch {
			p.fastEpoch = e
			p.nextKeepalive = now
		}
		if fastCheckActive(now) && timeout > fastDeathTimeout {
			timeout = fastDeathTimeout
		}
	}

	st.silent, st.dead = p.l.silentFor(now, timeout)
	if st.dead {
		return st
	}
	st.unanswered = p.l.unanswered(now)
	pongs := p.l.pongs.Load()
	if p.slow {
		// Из карантина — только по ответам сервера, а не потому, что порог
		// вырос (экран выключили: 3 с → 6 с) или процесс проснулся.
		if st.unanswered > 0 || froze {
			p.slowPongs = pongs
			st.slow = p.l.pongSeen.Load()
		} else {
			st.slow = pongs-p.slowPongs < slowExitPongs
		}
	} else {
		limit := slowLimit
		if !sleeping && p.l.pongSeen.Load() && p.l.suspect(now) {
			// Проверить сразу (не чаще keepaliveRetryAfter).
			if now.Sub(p.lastKeepalive) >= keepaliveRetryAfter && st.unanswered == 0 {
				p.nextKeepalive = now
			}
			if p.l.peersAnswering(now) {
				limit = suspectSlowAfter
			}
		}
		st.slow = p.l.pongSeen.Load() && st.unanswered > limit
		if st.slow {
			// Только что попал в карантин: проверять часто, чтобы вернуть сразу.
			p.nextKeepalive = now
			p.slowPongs = pongs
		}
	}
	p.slow = st.slow
	if st.slow {
		interval = slowProbeInterval
	}
	// 2.2.57: одна потерянная проверка — ещё не молчание потока. До карантина
	// повторяем её каждую секунду: при потере 10 % пакетов живой поток иначе
	// уходил в карантин раз в минуту (журнал 27.12).
	if !st.slow && p.l.pongSeen.Load() && st.unanswered > 0 && now.Sub(p.lastKeepalive) >= keepaliveRetryAfter {
		p.nextKeepalive = now
	}
	if !now.Before(p.nextKeepalive) {
		st.sendKeepalive = true
		p.lastKeepalive = now
		p.nextKeepalive = now.Add(interval)
		if sleeping && !st.slow {
			// 2.2.22: экран выключен — все потоки шлют keepalive по общему такту
			// (кратно interval по часам), одной пачкой. Раньше каждый поток слал по
			// своему отсчёту, пакет уходил каждые 3–5 с и модем не засыпал.
			p.nextKeepalive = now.Truncate(interval).Add(interval)
		}
	}
	return st
}
