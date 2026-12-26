package main

// Журнал для разбора «обрывов»: раз в 30 с строка по потокам (пинг каждого,
// кто в карантине) и отметка [ЗАМИРАНИЕ], когда данные уходят в туннель, а
// ответа нет. Пинг в строке [СТАТИСТИКА] — минимум по всем потокам, поэтому
// один зависший поток по нему не виден.

import (
	"fmt"
	"log"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	workersReportEvery = 30 * time.Second
	// stallMin — замирание короче не отмечаем (обычная пауза между запросами).
	stallMin = 6 * time.Second
	// stallOngoingAt — долгое замирание отмечаем, не дожидаясь конца.
	stallOngoingAt = 15 * time.Second
	// stallMinUpBytes — сколько должно уйти в туннель за замирание: keepalive
	// WireGuard (32 байта раз в 25 с) замиранием не считается.
	stallMinUpBytes = 1024
)

// activeDispatcher — диспетчер работающего туннеля, для строки по потокам.
var activeDispatcher atomic.Pointer[Dispatcher]

type workerView struct {
	id         int
	rttMs      int64
	slow       bool
	unanswered time.Duration
}

func (d *Dispatcher) snapshotWorkers(now time.Time) []workerView {
	d.mu.Lock()
	defer d.mu.Unlock()
	out := make([]workerView, 0, len(d.workers))
	for _, w := range d.workers {
		v := workerView{id: w.ID, slow: w.Slow.Load()}
		if w.Live != nil {
			if us := w.Live.rttUs.Load(); us > 0 {
				v.rttMs = usToMs(us)
			}
			v.unanswered = w.Live.unanswered(now)
		}
		out = append(out, v)
	}
	return out
}

// slowList — «#12 нет ответа 6 с, #5 нет ответа 4 с» или пусто.
func slowList(ws []workerView) string {
	var parts []string
	for _, w := range ws {
		if w.slow {
			parts = append(parts, fmt.Sprintf("#%d нет ответа %d с", w.id, int(w.unanswered.Seconds())))
		}
	}
	return strings.Join(parts, ", ")
}

// formatWorkersReport — строка [ПОТОКИ] (без префикса времени).
func formatWorkersReport(ws []workerView) string {
	if len(ws) == 0 {
		return ""
	}
	var rtts []int64
	worstID, worst := 0, int64(0)
	slow := 0
	for _, w := range ws {
		if w.slow {
			slow++
		}
		if w.rttMs > 0 {
			rtts = append(rtts, w.rttMs)
			if w.rttMs > worst {
				worst, worstID = w.rttMs, w.id
			}
		}
	}
	var b strings.Builder
	fmt.Fprintf(&b, "[ПОТОКИ] В работе %d, в карантине %d", len(ws)-slow, slow)
	if len(rtts) > 0 {
		sort.Slice(rtts, func(i, j int) bool { return rtts[i] < rtts[j] })
		fmt.Fprintf(&b, " | пинг потоков: мин %d / медиана %d / макс %d мс (#%d)",
			rtts[0], rtts[len(rtts)/2], rtts[len(rtts)-1], worstID)
	}
	if s := slowList(ws); s != "" {
		b.WriteString(" | без трафика: ")
		b.WriteString(s)
	}
	return b.String()
}

// stallWatch замечает, что данные в туннель уходят, а обратно не приходит ничего.
type stallWatch struct {
	lastUp, lastDown int64
	since            time.Time
	upDuring         int64
	reportedOngoing  bool
	primed           bool
}

// check — один тик статистики. Возвращает строку для журнала или "".
func (s *stallWatch) check(now time.Time, up, down int64, tick time.Duration, slow string) string {
	if !s.primed {
		s.lastUp, s.lastDown, s.primed = up, down, true
		return ""
	}
	du, dd := up-s.lastUp, down-s.lastDown
	s.lastUp, s.lastDown = up, down
	if dd == 0 && du > 0 {
		if s.since.IsZero() {
			s.since = now.Add(-tick)
			s.upDuring = 0
			s.reportedOngoing = false
		}
		s.upDuring += du
		if dur := now.Sub(s.since); dur >= stallOngoingAt && !s.reportedOngoing && s.upDuring >= stallMinUpBytes {
			s.reportedOngoing = true
			return stallLine("уже", dur, s.upDuring, slow)
		}
		return ""
	}
	if s.since.IsZero() {
		return ""
	}
	dur := now.Sub(s.since).Truncate(time.Second) - tick
	up0 := s.upDuring
	s.since = time.Time{}
	if dur < stallMin || up0 < stallMinUpBytes {
		return ""
	}
	return stallLine("было", dur, up0, slow)
}

func stallLine(kind string, dur time.Duration, up int64, slow string) string {
	line := fmt.Sprintf("[ЗАМИРАНИЕ] %s %d с: в туннель ушло %.1f КБ, ответа не было", kind, int(dur.Seconds()), float64(up)/1024)
	if slow != "" {
		line += "; без трафика: " + slow
	}
	return line
}

// workersJournal — часть цикла статистики: замирания и строка по потокам.
type workersJournal struct {
	stall      stallWatch
	nextReport time.Time
}

func (j *workersJournal) tick(now time.Time, up, down int64, tick time.Duration) {
	d := activeDispatcher.Load()
	var ws []workerView
	if d != nil {
		ws = d.snapshotWorkers(now)
	}
	if line := j.stall.check(now, up, down, tick, slowList(ws)); line != "" {
		log.Println(line)
	}
	if line := health.takeDropReport(now); line != "" {
		log.Println(line)
	}
	if line, reset := health.checkStall(now, ws, lowPowerMode.Load()); line != "" {
		log.Println(line)
		if reset {
			tunnelResetEpoch.Add(1)
		}
	}
	if line := losses.report(now); line != "" {
		log.Println(line)
	}
	if d != nil {
		if line := smooth.report(now, atomic.LoadUint64(&d.tunDroppedCount)); line != "" {
			log.Println(line)
		}
	}
	if j.nextReport.IsZero() {
		j.nextReport = now.Add(workersReportEvery)
		return
	}
	if now.Before(j.nextReport) {
		return
	}
	j.nextReport = now.Add(workersReportEvery)
	if line := formatWorkersReport(ws); line != "" {
		log.Println(line)
	}
}

// quarantineLog собирает уходы в карантин и возвраты за секунду в одну строку:
// когда замирают все потоки сразу, раньше это было 18 строк подряд.
var quarantineLog quarantineEvents

type quarantineEvents struct {
	mu      sync.Mutex
	in, out []string
	pending bool
}

func (q *quarantineEvents) note(enter bool, item string) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if enter {
		q.in = append(q.in, item)
	} else {
		q.out = append(q.out, item)
	}
	if !q.pending {
		q.pending = true
		time.AfterFunc(time.Second, q.flush)
	}
}

func (q *quarantineEvents) flush() {
	q.mu.Lock()
	in, out := q.in, q.out
	q.in, q.out, q.pending = nil, nil, false
	q.mu.Unlock()
	working, total := -1, 0
	if d := activeDispatcher.Load(); d != nil {
		ws := d.snapshotWorkers(time.Now())
		total = len(ws)
		working = 0
		for _, w := range ws {
			if !w.slow {
				working++
			}
		}
	}
	for _, line := range formatQuarantine(in, out, working, total) {
		log.Println(line)
	}
}

// formatQuarantine — строки [ПОТОКИ] о карантине; working < 0 — счётчик неизвестен.
func formatQuarantine(in, out []string, working, total int) []string {
	tail := ""
	if working >= 0 {
		tail = fmt.Sprintf(" | в работе %d из %d", working, total)
	}
	var lines []string
	if len(in) > 0 {
		lines = append(lines, "[ПОТОКИ] В карантин (не отвечают): "+strings.Join(in, ", ")+
			" — без трафика, проверяю каждую секунду"+tail)
	}
	if len(out) > 0 {
		lines = append(lines, "[ПОТОКИ] Снова отвечают: "+strings.Join(out, ", ")+" — возвращены в работу"+tail)
	}
	return lines
}
