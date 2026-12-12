package main

import (
	"encoding/binary"
	"sync"
	"sync/atomic"
	"time"
)

// Пинг до сервера — время между отправкой keepalive и ответом сервера на него.
// Отдельных пакетов не шлём: keepalive и так уходит каждые несколько секунд.
// За окно статистики берём минимум по всем потокам: он меньше всего искажён
// очередью данных перед keepalive.

var pingWindowMinUs atomic.Int64 // минимум за текущее окно, мкс; 0 — замеров не было

// pingStaleAfter — сколько показывать последний замер, если новых нет.
const pingStaleAfter = 20 * time.Second

func notePingSample(rtt time.Duration) {
	us := rtt.Microseconds()
	if us <= 0 || rtt > 10*time.Second {
		return
	}
	for {
		cur := pingWindowMinUs.Load()
		if cur != 0 && cur <= us {
			return
		}
		if pingWindowMinUs.CompareAndSwap(cur, us) {
			return
		}
	}
}

// Чужие серверы (WDTT Plus, RtpTun) на keepalive не отвечают. Тогда пинг —
// время рукопожатия WireGuard: инициация уходит от локального WireGuard через
// туннель, ответ приходит от WireGuard сервера. Рукопожатие бывает раз в ~2 мин,
// поэтому такой замер показывается дольше.
var wgWindowMinUs atomic.Int64

const wgPingStaleAfter = 150 * time.Second

var wgHandshakes = struct {
	sync.Mutex
	idx  [8]uint32
	sent [8]int64
	next int
}{}

// noteWgUp — пакет от локального WireGuard к серверу.
func noteWgUp(b []byte, now time.Time) {
	if len(b) != 148 || b[0] != 1 || b[1] != 0 || b[2] != 0 || b[3] != 0 {
		return
	}
	h := &wgHandshakes
	h.Lock()
	h.idx[h.next] = binary.LittleEndian.Uint32(b[4:8])
	h.sent[h.next] = now.UnixNano()
	h.next = (h.next + 1) % len(h.idx)
	h.Unlock()
}

// noteWgDown — пакет от сервера к локальному WireGuard.
func noteWgDown(b []byte, now time.Time) {
	if len(b) != 92 || b[0] != 2 || b[1] != 0 || b[2] != 0 || b[3] != 0 {
		return
	}
	receiver := binary.LittleEndian.Uint32(b[8:12])
	h := &wgHandshakes
	h.Lock()
	var sent int64
	for i, idx := range h.idx {
		if idx == receiver && h.sent[i] > 0 {
			sent = h.sent[i]
			h.sent[i] = 0
			break
		}
	}
	h.Unlock()
	if sent == 0 {
		return
	}
	rtt := time.Duration(now.UnixNano() - sent)
	us := rtt.Microseconds()
	if us <= 0 || rtt > 10*time.Second {
		return
	}
	for {
		cur := wgWindowMinUs.Load()
		if cur != 0 && cur <= us {
			return
		}
		if wgWindowMinUs.CompareAndSwap(cur, us) {
			return
		}
	}
}

// pingReporter хранит последний показанный пинг между окнами статистики.
type pingReporter struct {
	lastMs  int64
	lastAt  time.Time
	staleIn time.Duration
}

func usToMs(us int64) int64 {
	ms := (us + 500) / 1000
	if ms == 0 {
		ms = 1
	}
	return ms
}

// next закрывает окно и возвращает пинг в мс для строки статистики (0 — нет данных).
func (r *pingReporter) next(now time.Time) int64 {
	wg := wgWindowMinUs.Swap(0)
	if us := pingWindowMinUs.Swap(0); us > 0 {
		r.lastMs, r.lastAt, r.staleIn = usToMs(us), now, pingStaleAfter
	} else if wg > 0 && (r.lastMs == 0 || r.staleIn == wgPingStaleAfter) {
		// Замер по рукопожатию — только когда сервер не даёт ответов на keepalive.
		r.lastMs, r.lastAt, r.staleIn = usToMs(wg), now, wgPingStaleAfter
	}
	if r.lastMs > 0 && now.Sub(r.lastAt) > r.staleIn {
		r.lastMs = 0
	}
	return r.lastMs
}
