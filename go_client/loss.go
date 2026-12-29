package main

import (
	"encoding/binary"
	"fmt"
	"log"
	"sync"
	"sync/atomic"
	"time"
)

// Счёт потерь (2.2.49). Keepalive несёт номер, сервер в ответе повторяет его и
// сообщает, сколько keepalive этого потока дошло. По двум соседним ответам видно,
// в какую сторону пропал пакет: к серверу или обратно. Старый сервер метку не
// читает и отвечает одним байтом — тогда потери не считаются.
//
// Те же смещения — в server/loss.go.
const (
	lossMark       = 0x4C
	lossMarkAt     = 17 // после 0xFF и 16 байт идентификатора
	lossPongLen    = 10
	lossReportTime = 5 * time.Minute
)

// putLossMark пишет в keepalive номер и число полученных ответов (младшие 16 бит).
func putLossMark(pkt []byte, seq uint32, pongs int64) {
	pkt[lossMarkAt] = lossMark
	binary.BigEndian.PutUint32(pkt[lossMarkAt+1:], seq)
	binary.BigEndian.PutUint16(pkt[lossMarkAt+5:], uint16(pongs))
}

// readLossPong — ответ сервера с меткой: номер keepalive и сколько их дошло.
func readLossPong(b []byte) (seq, received uint32, ok bool) {
	if len(b) != lossPongLen || b[0] != keepaliveByte || b[1] != lossMark {
		return 0, 0, false
	}
	return binary.BigEndian.Uint32(b[2:]), binary.BigEndian.Uint32(b[6:]), true
}

// lossTrack — счёт одного потока; читает только его Reader.
type lossTrack struct{ seq, received uint32 }

// lossCount — отправлено и потеряно в каждую сторону.
type lossCount struct{ up, upLost, down, downLost int }

func (c *lossCount) add(o lossCount) {
	c.up += o.up
	c.upLost += o.upLost
	c.down += o.down
	c.downLost += o.downLost
}

// next — что случилось между прошлым ответом и этим. Опоздавший ответ пропускается.
func (t *lossTrack) next(seq, received uint32) lossCount {
	if seq <= t.seq || received <= t.received {
		return lossCount{}
	}
	sent, got := int(seq-t.seq), int(received-t.received)
	t.seq, t.received = seq, received
	return lossCount{up: sent, upLost: max(0, sent-got), down: got, downLost: got - 1}
}

// recentLoss — потери к серверу за последние 100–200 keepalive (2.2.59): больше
// 3 % — отправке нужно больше копий (small_dup.go), меньше 2 % — уже нет.
type recentLoss struct {
	up, lost int
	high     atomic.Bool
}

const recentLossMin = 40 // меньше замеров — доля ещё случайна

// add возвращает true, если решение изменилось.
func (r *recentLoss) add(c lossCount) bool {
	r.up += c.up
	r.lost += c.upLost
	was := r.high.Load()
	if r.up >= recentLossMin {
		if r.lost*100 > r.up*3 {
			r.high.Store(true)
		} else if r.lost*100 < r.up*2 {
			r.high.Store(false)
		}
	}
	if r.up >= 200 {
		r.up, r.lost = r.up/2, r.lost/2
	}
	return r.high.Load() != was
}

type lossJournal struct {
	recentDirect, recentVK recentLoss

	mu         sync.Mutex
	direct, vk lossCount
	next       time.Time
}

var losses lossJournal

func (j *lossJournal) note(direct bool, c lossCount) {
	j.mu.Lock()
	defer j.mu.Unlock()
	total, recent, path := &j.vk, &j.recentVK, "через VK"
	if direct {
		total, recent, path = &j.direct, &j.recentDirect, "напрямую"
	}
	total.add(c)
	if recent.add(c) {
		if recent.high.Load() {
			log.Printf("[ПОТЕРИ] %s: к серверу больше 3%% — копий при отправке до %d в секунду", path, dataDupLossPerSec)
		} else {
			log.Printf("[ПОТЕРИ] %s: к серверу меньше 2%% — копий при отправке до %d в секунду", path, dataDupPerSec)
		}
	}
}

// recentPercent — потери к серверу за последние сотни keepalive, по пути с большим
// числом замеров (2.2.71, для главного экрана). ok=false — замеров ещё мало.
func (j *lossJournal) recentPercent() (float64, bool) {
	j.mu.Lock()
	defer j.mu.Unlock()
	r := &j.recentVK
	if j.recentDirect.up > r.up {
		r = &j.recentDirect
	}
	if r.up < recentLossMin {
		return 0, false
	}
	return 100 * float64(r.lost) / float64(r.up), true
}

// dataDupLimit — предел копий пакетов с данными для пути, по которому идёт трафик.
func (j *lossJournal) dataDupLimit(direct bool) int {
	r := &j.recentVK
	if direct {
		r = &j.recentDirect
	}
	if r.high.Load() {
		return dataDupLossPerSec
	}
	return dataDupPerSec
}

func lossPart(lost, all int) string {
	if all == 0 {
		return "нет данных"
	}
	return fmt.Sprintf("%.1f%% (%d из %d)", 100*float64(lost)/float64(all), lost, all)
}

func (c lossCount) String() string {
	return "к серверу " + lossPart(c.upLost, c.up) + ", от сервера " + lossPart(c.downLost, c.down)
}

// report — строка раз в lossReportTime или "".
func (j *lossJournal) report(now time.Time) string {
	j.mu.Lock()
	defer j.mu.Unlock()
	if j.next.IsZero() {
		j.next = now.Add(lossReportTime)
		return ""
	}
	if now.Before(j.next) {
		return ""
	}
	j.next = now.Add(lossReportTime)
	d, v := j.direct, j.vk
	j.direct, j.vk = lossCount{}, lossCount{}
	line := ""
	if d.up > 0 {
		line += " | напрямую: " + d.String()
	}
	if v.up > 0 {
		line += " | через VK: " + v.String()
	}
	if line == "" {
		return ""
	}
	return "[ПОТЕРИ] За 5 мин" + line
}
