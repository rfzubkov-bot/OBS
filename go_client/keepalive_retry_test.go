package main

import (
	"sync/atomic"
	"testing"
	"time"
)

// Потеряны две проверки подряд: поток не уходит в карантин. Не отвечает совсем —
// уходит так же быстро, как раньше.
func TestKeepaliveRetryAvoidsFalseQuarantine(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	l := newSessionLivenessShared(now, new(atomic.Bool))
	l.notePong(now)
	p := newLivenessPlanner(l, now)

	sent := 0
	for i := 0; i < 60; i++ {
		now = now.Add(livenessTick)
		st := p.step(now, false)
		if st.slow {
			t.Fatalf("карантин из-за двух потерянных проверок, такт %d", i)
		}
		if st.sendKeepalive {
			sent++
			l.noteKeepaliveSent(now)
			if sent%3 == 0 {
				l.notePong(now.Add(100 * time.Millisecond))
			}
		}
	}

	start := now
	for i := 0; i < 12; i++ {
		now = now.Add(livenessTick)
		st := p.step(now, false)
		if st.slow {
			if d := now.Sub(start); d > keepaliveInterval+slowAfter+2*livenessTick {
				t.Fatalf("карантин слишком поздно: %v", d)
			}
			return
		}
		if st.sendKeepalive {
			l.noteKeepaliveSent(now)
		}
	}
	t.Fatal("молчащий поток не ушёл в карантин")
}

// Старый сервер не отвечает на проверки: повторов нет.
func TestKeepaliveRetryNotForOldServer(t *testing.T) {
	now := time.Unix(1_000_000, 0)
	l := newSessionLivenessShared(now, new(atomic.Bool))
	p := newLivenessPlanner(l, now)
	sent := 0
	for i := 0; i < 60; i++ {
		now = now.Add(livenessTick)
		if p.step(now, false).sendKeepalive {
			sent++
			l.noteKeepaliveSent(now)
		}
	}
	if sent != 12 {
		t.Fatalf("за минуту %d проверок, нужно 12", sent)
	}
}
