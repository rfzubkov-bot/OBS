package main

// Здоровье туннеля целиком, а не отдельного потока.
//
// Журналы 08–09.12 показали два случая, где карантин одного потока не
// помогает: все 18 потоков падают разом (VK закрыл звонок, пропала сеть) и
// весь туннель стоит — VK выдаёт relay, а сервер не отвечает ни через один
// поток. Здесь:
//   - массовый обрыв: за 3 с умерло не меньше половины потоков — новые креды
//     для всех групп (старые часто уже не работают) и переподключение волнами;
//   - весь туннель стоит: все потоки в карантине 10 с — снимаем их сразу, не
//     дожидаясь 15/60 с, и пишем в журнал, похоже ли это на пропажу интернета
//     у телефона или на молчание сервера.

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// massDropWindow — за какое время смерти потоков считаются одним обрывом.
	massDropWindow = 3 * time.Second
	// massDropRepeat — новые креды после массового обрыва не чаще (капча VK).
	massDropRepeat = 60 * time.Second
	// recoveryWaveWait — сколько остальные потоки ждут первую волну.
	recoveryWaveWait = 8 * time.Second
	// recoveryWindow — сколько после обрыва действует переподключение волнами.
	recoveryWindow = 20 * time.Second
	// firstWaveSize — сколько потоков группы идут в первой волне.
	firstWaveSize = 2

	// stallAllSlow — все потоки в карантине столько — туннель стоит.
	stallAllSlow = 10 * time.Second
	// stallResetMin/Max — как часто снимать все потоки разом, пока туннель
	// стоит: 30 с, затем вдвое дольше, но не реже раза в 5 мин.
	stallResetMin = 30 * time.Second
	stallResetMax = 5 * time.Minute
	// errorMemory — за сколько последних секунд ошибки идут в разбор причины.
	errorMemory = 30 * time.Second
	// recoveredHold — «снова работает», только если половина потоков отвечает
	// столько подряд. Раньше хватало одного поднявшегося (READY) потока, и
	// при стоящем сервере туннель сбрасывался каждые 30 с (журнал 09.12, 13:47).
	recoveredHold = 10 * time.Second
	// backoffForget — после стольких минут нормальной работы пауза между
	// сбросами снова начинается с 30 с.
	backoffForget = 2 * time.Minute
)

// health — один на процесс клиента.
var health = &tunnelHealth{}

// tunnelResetEpoch растёт, когда весь туннель стоит: каждый поток, начавшийся
// раньше, снимается и переподключается (см. session.go).
var tunnelResetEpoch atomic.Int64

// credsEpoch растёт при массовом обрыве: группы берут свежие креды.
var credsEpoch atomic.Int64

type errKind int

const (
	errOther errKind = iota
	errDial          // не удалось даже подключиться к TURN (нет интернета/VK)
	errServerSilent  // relay выдан, а сервер не отвечает
)

type tunnelHealth struct {
	mu    sync.Mutex
	total int

	deaths       []deathMark
	lastMassDrop time.Time
	readyAfter   int // сколько потоков поднялось после последнего обрыва

	// Итог массового обрыва пишется через massDropWindow, когда известно,
	// сколько потоков упало на самом деле (раньше всегда «9 из 18»).
	dropOpen   bool
	dropAt     time.Time
	dropDeaths []deathMark

	errs []errMark

	stallSince     time.Time // эпизод «туннель стоит» начался тогда
	slowSince      time.Time // все потоки в карантине (или их нет) непрерывно с
	stallReported  bool
	nextStallReset time.Time
	stallBackoff   time.Duration
	okSince        time.Time // половина потоков отвечает непрерывно с
}

type deathMark struct {
	at    time.Time
	turn  string
	group int
}

type errMark struct {
	at   time.Time
	kind errKind
}

func (h *tunnelHealth) setTotal(n int) {
	h.mu.Lock()
	h.total = n
	h.mu.Unlock()
}

// classifyErr — к какой причине отнести ошибку потока.
func classifyErr(err error) errKind {
	if err == nil {
		return errOther
	}
	s := strings.ToLower(err.Error())
	switch {
	case strings.Contains(s, "server_silent"):
		return errServerSilent
	case strings.Contains(s, "подключение turn"), strings.Contains(s, "dial tcp"), strings.Contains(s, "dial udp"),
		strings.Contains(s, "network is unreachable"), strings.Contains(s, "no route to host"),
		strings.Contains(s, "no such host"):
		return errDial
	}
	return errOther
}

// noteError — поток упал или не поднялся с ошибкой err.
func (h *tunnelHealth) noteError(now time.Time, err error) {
	k := classifyErr(err)
	if k == errOther {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	h.errs = append(h.errs, errMark{at: now, kind: k})
	h.pruneErrs(now)
}

func (h *tunnelHealth) pruneErrs(now time.Time) {
	i := 0
	for i < len(h.errs) && now.Sub(h.errs[i].at) > errorMemory {
		i++
	}
	h.errs = h.errs[i:]
}

// noteReady — поток поднялся и зарегистрирован.
func (h *tunnelHealth) noteReady() {
	h.mu.Lock()
	h.readyAfter++
	h.mu.Unlock()
}

// noteDeath — работавший поток умер (group — номер группы, 0 если неизвестен).
// Массовый обрыв сразу поднимает credsEpoch; строку [ОБРЫВ ВСЕХ] с итогом
// отдаёт takeDropReport через massDropWindow.
func (h *tunnelHealth) noteDeath(now time.Time, turn string, group int) {
	h.mu.Lock()
	defer h.mu.Unlock()
	m := deathMark{at: now, turn: turn, group: group}
	if h.dropOpen && now.Sub(h.dropAt) <= massDropWindow {
		h.dropDeaths = append(h.dropDeaths, m)
		return
	}
	h.deaths = append(h.deaths, m)
	i := 0
	for i < len(h.deaths) && now.Sub(h.deaths[i].at) > massDropWindow {
		i++
	}
	h.deaths = h.deaths[i:]
	need := h.total / 2
	if need < 3 {
		need = 3
	}
	if len(h.deaths) < need {
		return
	}
	if !h.lastMassDrop.IsZero() && now.Sub(h.lastMassDrop) < massDropRepeat {
		return
	}
	h.lastMassDrop = now
	h.readyAfter = 0
	h.dropOpen = true
	h.dropAt = h.deaths[0].at
	h.dropDeaths = h.deaths
	h.deaths = nil
	credsEpoch.Add(1)
}

// takeDropReport — строка [ОБРЫВ ВСЕХ], когда окно обрыва закрылось, иначе "".
func (h *tunnelHealth) takeDropReport(now time.Time) string {
	h.mu.Lock()
	defer h.mu.Unlock()
	if !h.dropOpen || now.Sub(h.dropAt) <= massDropWindow {
		return ""
	}
	h.dropOpen = false
	byTurn := map[string]int{}
	byGroup := map[int]int{}
	for _, d := range h.dropDeaths {
		byTurn[d.turn]++
		if d.group > 0 {
			byGroup[d.group]++
		}
	}
	n := len(h.dropDeaths)
	h.dropDeaths = nil
	var hosts []string
	for t, c := range byTurn {
		hosts = append(hosts, fmt.Sprintf("%s ×%d", t, c))
	}
	sort.Strings(hosts)
	var groups []string
	gids := make([]int, 0, len(byGroup))
	for g := range byGroup {
		gids = append(gids, g)
	}
	sort.Ints(gids)
	for _, g := range gids {
		groups = append(groups, fmt.Sprintf("#%d ×%d", g, byGroup[g]))
	}
	line := fmt.Sprintf("[ОБРЫВ ВСЕХ] За %d с упало %d из %d потоков (TURN: %s",
		int(massDropWindow.Seconds()), n, h.total, strings.Join(hosts, ", "))
	if len(groups) > 0 {
		line += "; группы: " + strings.Join(groups, ", ")
	}
	return line + ") — беру свежие креды и переподключаю волнами"
}

// recovering — идёт переподключение после массового обрыва, и первая волна
// ещё не поднялась.
func (h *tunnelHealth) recovering(now time.Time) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.lastMassDrop.IsZero() || now.Sub(h.lastMassDrop) > recoveryWindow {
		return false
	}
	return h.readyAfter < firstWaveSize
}

// stallVerdict — почему стоит весь туннель, по ошибкам последних 30 с.
func (h *tunnelHealth) stallVerdict(now time.Time) errKind {
	h.pruneErrs(now)
	dial, silent := 0, 0
	for _, e := range h.errs {
		switch e.kind {
		case errDial:
			dial++
		case errServerSilent:
			silent++
		}
	}
	switch {
	case dial > 0 && dial >= silent:
		return errDial
	case silent > 0:
		return errServerSilent
	}
	return errOther
}

// checkStall — тик статистики (раз в 3 с). ws — потоки в диспетчере.
// Туннель стоит, если все потоки в карантине или ни одного рабочего потока
// нет, а переподключения падают с понятной причиной. Возвращает строку для
// журнала и true, если пора снять все потоки разом.
//
// Эпизод «стоит» заканчивается, только когда половина потоков 10 с подряд
// получает ответы сервера: подключившийся (READY), но молчащий поток не
// считается. Пауза между сбросами внутри эпизода растёт 30 с → 1 → 2 → 5 мин
// и забывается после 2 мин нормальной работы.
func (h *tunnelHealth) checkStall(now time.Time, ws []workerView, sleeping bool) (string, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	allSlow := len(ws) > 0
	answering := 0
	for _, w := range ws {
		if !w.slow {
			allSlow = false
			if w.rttMs > 0 {
				answering++
			}
		}
	}
	need := h.total / 2
	if need < 1 {
		need = (len(ws) + 1) / 2
	}
	if need < 1 {
		need = 1
	}
	healthy := answering >= need
	verdict := h.stallVerdict(now)
	empty := len(ws) == 0 && verdict != errOther

	if healthy {
		if h.okSince.IsZero() {
			h.okSince = now
		}
		if now.Sub(h.okSince) >= backoffForget {
			h.stallBackoff = 0
			h.nextStallReset = time.Time{}
		}
	} else {
		h.okSince = time.Time{}
	}

	if !allSlow && !empty {
		h.slowSince = time.Time{}
		if h.stallSince.IsZero() {
			return "", false
		}
		if !healthy || now.Sub(h.okSince) < recoveredHold {
			return "", false // поднимается, но ещё не работает
		}
		dur := now.Sub(h.stallSince)
		h.stallSince = time.Time{}
		if h.stallReported {
			h.stallReported = false
			return fmt.Sprintf("[ТУННЕЛЬ] Снова работает (стоял %d с, отвечают %d из %d потоков)",
				int(dur.Seconds()), answering, len(ws)), false
		}
		return "", false
	}
	if h.stallSince.IsZero() {
		h.stallSince = now
	}
	if h.slowSince.IsZero() {
		h.slowSince = now
		return "", false
	}
	if now.Sub(h.slowSince) < stallAllSlow {
		return "", false
	}
	if !h.nextStallReset.IsZero() && now.Before(h.nextStallReset) {
		return "", false
	}
	if h.stallBackoff == 0 {
		h.stallBackoff = stallResetMin
	} else if h.stallBackoff < stallResetMax {
		h.stallBackoff *= 2
		if h.stallBackoff > stallResetMax {
			h.stallBackoff = stallResetMax
		}
	}
	h.nextStallReset = now.Add(h.stallBackoff)
	h.stallReported = true
	dur := now.Sub(h.stallSince)
	var why string
	switch verdict {
	case errDial:
		why = "VK (TURN) не отвечает — похоже, у телефона пропал интернет"
	case errServerSilent:
		why = "Сервер не отвечает: VK выдаёт relay, но ответа от сервера нет ни через один поток"
	default:
		why = "все потоки в карантине"
	}
	if !allSlow {
		return fmt.Sprintf("[ТУННЕЛЬ] Нет ни одного рабочего потока %d с: %s", int(dur.Seconds()), why), false
	}
	wait := livenessTimeout
	if sleeping {
		wait = livenessTimeoutSleep
	}
	return fmt.Sprintf("[ТУННЕЛЬ] Стоит весь туннель %d с (%d потоков): %s. Переподключаю сразу, не дожидаясь %d с (следующий сброс не раньше чем через %d с)",
		int(dur.Seconds()), len(ws), why, int(wait.Seconds()), int(h.stallBackoff.Seconds())), true
}

// handshakeTimeoutFor — сколько ждать DTLS-рукопожатие. Первый запуск — 20 с
// (медленная сеть при старте — норма). Повтор после сбоя — 8 с: через VK
// рукопожатие занимает доли секунды, а 20 с ожидания застрявшего потока
// тянули восстановление (журнал 08.12: 16 из 18 по 20 с). С третьей неудачи
// подряд — снова 20 с: возможно, сеть действительно медленная.
func handshakeTimeoutFor(attempt int) time.Duration {
	if attempt >= 1 && attempt <= 2 {
		return 8 * time.Second
	}
	return dtlsHandshakeTimeout
}

// netChangeAt — когда приложение сообщило о смене сети (NET_CHANGE, UnixNano).
var netChangeAt atomic.Int64

// netChangeSettle — сколько ждать решения приложения о перезапуске после
// NET_CHANGE: 5 с стабилизации плюс запас.
const netChangeSettle = 12 * time.Second

// netDownRetryDelay — пауза потока, когда сети нет («network is unreachable»):
// сеть не появится через 1–3 с, а частые попытки только засоряют журнал.
const netDownRetryDelay = 5 * time.Second

// isNetDownErr — у телефона нет маршрута в сеть (сеть пропала или меняется).
// errLower — текст ошибки в нижнем регистре.
func isNetDownErr(errLower string) bool {
	return strings.Contains(errLower, "network is unreachable") ||
		strings.Contains(errLower, "no route to host")
}

// waitNetChangeSettled ждёт, пока после NET_CHANGE пройдёт netChangeSettle.
// false — процесс останавливают (ctx отменён), креды брать не нужно.
func waitNetChangeSettled(ctx context.Context) bool {
	at := netChangeAt.Load()
	if at == 0 {
		return true
	}
	left := netChangeSettle - time.Since(time.Unix(0, at))
	if left <= 0 {
		return true
	}
	select {
	case <-ctx.Done():
		return false
	case <-time.After(left):
		return true
	}
}
