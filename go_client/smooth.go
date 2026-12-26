package main

import (
	"encoding/binary"
	"fmt"
	"sync"
	"sync/atomic"
	"time"
)

// Плавность (2.2.57). Зависание видео в журнале не было видно: потоки живы, пинг
// ровный, а запрос ждёт ответа секунды. Здесь для соединений TCP внутри туннеля
// считается, сколько ждали ответа и сколько пакетов пришлось повторить. Адреса и
// сайты в журнал не попадают.
const (
	smoothReportTime = 5 * time.Minute
	smoothFlowIdle   = 30 * time.Second
	smoothFlowMax    = 4096
)

type smoothKey struct {
	ip           [4]byte // адрес сайта
	local, sport uint16
}

type smoothFlow struct {
	upNext, downNext uint32 // номер байта, следующий за последним
	upSeen, downSeen bool
	waitFrom         time.Time // запрос отправлен, ответа ещё не было
	last             time.Time
}

type smoothCount struct {
	answered, over1, over3, lost int
	longest                      time.Duration
	up, upAgain, down, downAgain int
}

type smoothJournal struct {
	mu       sync.Mutex
	flows    map[smoothKey]*smoothFlow
	c        smoothCount
	next     time.Time
	dropUp   uint64        // сколько всего потеряно к серверу на прошлом отчёте
	dropDown atomic.Uint64 // пакеты от сервера, не поместившиеся в очередь приложения
}

var smooth = &smoothJournal{flows: map[smoothKey]*smoothFlow{}}

// tcpPart — порты, номер первого байта и длина данных пакета IPv4 TCP (SYN — один байт).
func tcpPart(pkt []byte) (sport, dport uint16, seq uint32, size int, ok bool) {
	if len(pkt) < 40 || pkt[0]>>4 != 4 || pkt[9] != 6 || binary.BigEndian.Uint16(pkt[6:8])&0x1fff != 0 {
		return
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl+20 {
		return
	}
	t := pkt[ihl:]
	size = len(t) - int(t[12]>>4)*4
	if size < 0 {
		return
	}
	if t[13]&0x02 != 0 {
		size++
	}
	return binary.BigEndian.Uint16(t[0:2]), binary.BigEndian.Uint16(t[2:4]), binary.BigEndian.Uint32(t[4:8]), size, true
}

// up — пакет из телефона в туннель.
func (j *smoothJournal) up(pkt []byte, now time.Time) {
	local, sport, seq, size, ok := tcpPart(pkt)
	// Один байт без SYN — проверка соединения приложением, не запрос.
	if !ok || size == 0 || (size == 1 && !isSetupPacket(pkt)) {
		return
	}
	k := smoothKey{local: local, sport: sport}
	copy(k.ip[:], pkt[16:20])
	j.mu.Lock()
	defer j.mu.Unlock()
	f := j.flows[k]
	if f == nil {
		if len(j.flows) >= smoothFlowMax {
			j.flows = map[smoothKey]*smoothFlow{}
		}
		f = &smoothFlow{}
		j.flows[k] = f
	}
	f.last = now
	j.c.up++
	end := seq + uint32(size)
	if f.upSeen && int32(end-f.upNext) <= 0 {
		j.c.upAgain++
	} else {
		f.upNext, f.upSeen = end, true
	}
	if f.waitFrom.IsZero() {
		f.waitFrom = now
	}
}

// down — пакет из туннеля в телефон.
func (j *smoothJournal) down(pkt []byte, now time.Time) {
	sport, local, seq, size, ok := tcpPart(pkt)
	if !ok {
		return
	}
	k := smoothKey{local: local, sport: sport}
	copy(k.ip[:], pkt[12:16])
	j.mu.Lock()
	defer j.mu.Unlock()
	f := j.flows[k]
	if f == nil {
		return
	}
	f.last = now
	if !f.waitFrom.IsZero() {
		d := now.Sub(f.waitFrom)
		f.waitFrom = time.Time{}
		j.c.answered++
		if d > time.Second {
			j.c.over1++
		}
		if d > 3*time.Second {
			j.c.over3++
		}
		if d > j.c.longest {
			j.c.longest = d
		}
	}
	if size == 0 {
		return
	}
	j.c.down++
	end := seq + uint32(size)
	if f.downSeen && int32(end-f.downNext) <= 0 {
		j.c.downAgain++
	} else {
		f.downNext, f.downSeen = end, true
	}
}

// report — строка раз в smoothReportTime или "", если запросов не было.
func (j *smoothJournal) report(now time.Time, droppedUp uint64) string {
	j.mu.Lock()
	defer j.mu.Unlock()
	if j.next.IsZero() {
		j.next = now.Add(smoothReportTime)
		return ""
	}
	if now.Before(j.next) {
		return ""
	}
	j.next = now.Add(smoothReportTime)
	for k, f := range j.flows {
		if now.Sub(f.last) > smoothFlowIdle {
			if !f.waitFrom.IsZero() {
				j.c.lost++
			}
			delete(j.flows, k)
		}
	}
	c := j.c
	j.c = smoothCount{}
	dropUp := droppedUp - j.dropUp
	j.dropUp = droppedUp
	dropDown := j.dropDown.Swap(0)
	if c.up == 0 {
		return ""
	}
	return fmt.Sprintf("[ПЛАВНОСТЬ] За 5 мин: ответов %d, дольше 1 с: %d, дольше 3 с: %d, без ответа: %d, самый долгий %.1f с"+
		" | повторы: к серверу %d из %d, от сервера %d из %d | не поместилось в очередь: к серверу %d, от сервера %d",
		c.answered, c.over1, c.over3, c.lost, c.longest.Seconds(),
		c.upAgain, c.up, c.downAgain, c.down, dropUp, dropDown)
}
