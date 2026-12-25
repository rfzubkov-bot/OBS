package main

import (
	"encoding/binary"
	"fmt"
	"sync"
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

type lossJournal struct {
	mu         sync.Mutex
	direct, vk lossCount
	next       time.Time
}

var losses lossJournal

func (j *lossJournal) note(direct bool, c lossCount) {
	j.mu.Lock()
	defer j.mu.Unlock()
	if direct {
		j.direct.add(c)
	} else {
		j.vk.add(c)
	}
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
