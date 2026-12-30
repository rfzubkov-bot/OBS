package main

import (
	"encoding/binary"
	"fmt"
	"log"
	"net"
	"sort"
	"strings"
	"sync"
	"time"
)

// Счёт потерь (2.2.49): keepalive новых клиентов несёт номер и число полученных
// ответов, сервер отвечает номером и числом дошедших keepalive. Формат — в
// go_client/loss.go. Старым клиентам — прежний ответ в один байт: длинный они
// приняли бы за данные.
const (
	lossMark        = 0x4C
	lossMarkAt      = 17
	lossKeepaliveSz = 25
	lossReportTime  = 10 * time.Minute
	lossReportWorst = 5
)

// lossTrack — счёт одного потока; работает только в его горутине чтения.
type lossTrack struct {
	seq, received uint32
	answered      uint32 // ответов отправлено до прошлого keepalive с меткой
	pongs         uint16 // сколько из них клиент получил
}

type lossCount struct{ up, upLost, down, downLost int }

func (c *lossCount) add(o lossCount) {
	c.up += o.up
	c.upLost += o.upLost
	c.down += o.down
	c.downLost += o.downLost
}

func lossPart(lost, all int) string {
	if all == 0 {
		return "нет данных"
	}
	// Опоздавший ответ вычитается уже в следующем интервале и уводит его ниже нуля.
	lost = max(0, lost)
	return fmt.Sprintf("%.1f%% (%d из %d)", 100*float64(lost)/float64(all), lost, all)
}

func (c lossCount) String() string {
	return "к серверу " + lossPart(c.upLost, c.up) + ", от сервера " + lossPart(c.downLost, c.down)
}

// read разбирает keepalive с меткой: ответ клиенту и потери с прошлого keepalive.
func (t *lossTrack) read(pkt []byte) (pong []byte, c lossCount, ok bool) {
	if len(pkt) < lossKeepaliveSz || pkt[lossMarkAt] != lossMark {
		return nil, c, false
	}
	seq := binary.BigEndian.Uint32(pkt[lossMarkAt+1:])
	pongs := binary.BigEndian.Uint16(pkt[lossMarkAt+5:])
	t.received++
	if seq > t.seq {
		c.up = int(seq - t.seq)
		c.upLost = c.up - 1
		if t.seq > 0 {
			c.down = int(t.received - 1 - t.answered)
			// Ответ на прошлый keepalive успевает дойти до отправки нового; на
			// частых проверках карантина он ещё в пути и досчитается следующим.
			c.downLost = c.down - int(pongs-t.pongs)
		}
		t.answered = t.received - 1
		t.seq, t.pongs = seq, pongs
	} else {
		c.upLost = -1 // опоздал, но дошёл: раньше посчитан потерянным
	}
	pong = make([]byte, 10)
	pong[0], pong[1] = 0xFF, lossMark
	binary.BigEndian.PutUint32(pong[2:], seq)
	binary.BigEndian.PutUint32(pong[6:], t.received)
	return pong, c, true
}

type lossJournal struct {
	mu      sync.Mutex
	devices map[string]*lossCount
	next    time.Time
}

var losses = lossJournal{devices: map[string]*lossCount{}}

func (j *lossJournal) note(deviceID string, c lossCount) {
	j.mu.Lock()
	defer j.mu.Unlock()
	d := j.devices[deviceID]
	if d == nil {
		d = &lossCount{}
		j.devices[deviceID] = d
	}
	d.add(c)
}

// report — строка раз в lossReportTime или "": все телефоны вместе и худшие отдельно.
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
	if len(j.devices) == 0 {
		return ""
	}
	var all lossCount
	ids := make([]string, 0, len(j.devices))
	for id, c := range j.devices {
		all.add(*c)
		ids = append(ids, id)
	}
	share := func(id string) float64 {
		c := j.devices[id]
		return float64(c.upLost+c.downLost) / float64(max(1, c.up+c.down))
	}
	sort.Slice(ids, func(a, b int) bool {
		if x, y := share(ids[a]), share(ids[b]); x != y {
			return x > y
		}
		return ids[a] < ids[b]
	})
	var parts []string
	for _, id := range ids[:min(len(ids), lossReportWorst)] {
		parts = append(parts, id+": "+j.devices[id].String())
	}
	line := fmt.Sprintf("[ПОТЕРИ] За 10 мин, телефонов %d: %s | %s", len(ids), all, strings.Join(parts, "; "))
	j.devices = map[string]*lossCount{}
	return line
}

func logLosses(now time.Time) {
	if line := losses.report(now); line != "" {
		log.Println(line)
	}
}

// answerKeepalive отвечает на keepalive и считает потери потока.
func answerKeepalive(conn net.Conn, pkt []byte, t *lossTrack, deviceID string) {
	if len(pkt) < 2 {
		return
	}
	if pong, c, ok := t.read(pkt); ok {
		losses.note(deviceID, c)
		_, _ = conn.Write(pong)
		return
	}
	_, _ = conn.Write(keepalivePong)
}
