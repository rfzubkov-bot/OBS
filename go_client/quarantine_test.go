package main

import (
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestQuarantineAfterUnansweredKeepalive(t *testing.T) {
	var seen atomic.Bool
	seen.Store(true)
	t0 := time.Unix(1000, 0)
	l := newSessionLivenessShared(t0, &seen)
	p := newLivenessPlanner(l, t0)

	l.noteKeepaliveSent(t0)
	st := p.step(t0.Add(2*time.Second), false)
	if st.slow {
		t.Fatal("2 s without an answer is not yet slow")
	}
	st = p.step(t0.Add(3500*time.Millisecond), false)
	if !st.slow || !st.sendKeepalive {
		t.Fatalf("3.5 s without an answer: want slow and an immediate probe, got %+v", st)
	}
	// A probe in quarantine does not reset the unanswered time.
	l.noteKeepaliveSent(t0.Add(3500 * time.Millisecond))
	st = p.step(t0.Add(4500*time.Millisecond), false)
	if !st.slow || !st.sendKeepalive {
		t.Fatalf("in quarantine: want slow with a probe every second, got %+v", st)
	}
	l.noteKeepaliveSent(t0.Add(4500 * time.Millisecond))
	l.notePong(t0.Add(4600 * time.Millisecond))
	st = p.step(t0.Add(5500*time.Millisecond), false)
	if !st.slow || !st.sendKeepalive {
		t.Fatal("one answer is not enough to leave quarantine")
	}
	l.noteKeepaliveSent(t0.Add(5500 * time.Millisecond))
	l.notePong(t0.Add(5600 * time.Millisecond))
	st = p.step(t0.Add(6500*time.Millisecond), false)
	if st.slow {
		t.Fatal("two answers in a row: must leave quarantine")
	}
	if l.rttUs.Load() != (100 * time.Millisecond).Microseconds() {
		t.Fatalf("rtt of the stream: %d us", l.rttUs.Load())
	}
}

// Экран выключили: порог карантина вырос с 3 до 6 с. Поток, который так и не
// ответил, не должен «вернуться в работу» (журнал 09.12, 09:29).
func TestQuarantineNotLeftWhenLimitGrows(t *testing.T) {
	var seen atomic.Bool
	seen.Store(true)
	t0 := time.Unix(1000, 0)
	l := newSessionLivenessShared(t0, &seen)
	p := newLivenessPlanner(l, t0)
	l.noteKeepaliveSent(t0)
	if st := p.step(t0.Add(3500*time.Millisecond), false); !st.slow {
		t.Fatal("3.5 s without an answer: slow")
	}
	l.noteKeepaliveSent(t0.Add(3500 * time.Millisecond))
	if st := p.step(t0.Add(4500*time.Millisecond), true); !st.slow {
		t.Fatal("screen off, still no answer: must stay in quarantine")
	}
}

// Один поздний ответ на старый keepalive и снова тишина — поток остаётся в карантине.
func TestQuarantineLatePongThenSilence(t *testing.T) {
	var seen atomic.Bool
	seen.Store(true)
	t0 := time.Unix(1000, 0)
	l := newSessionLivenessShared(t0, &seen)
	p := newLivenessPlanner(l, t0)
	l.noteKeepaliveSent(t0)
	p.step(t0.Add(3500*time.Millisecond), false)
	l.notePong(t0.Add(3600 * time.Millisecond))
	l.noteKeepaliveSent(t0.Add(4500 * time.Millisecond))
	if st := p.step(t0.Add(5500*time.Millisecond), false); !st.slow {
		t.Fatal("late pong, then the next probe unanswered: stay in quarantine")
	}
}

func TestQuarantineNeedsServerAnswers(t *testing.T) {
	var seen atomic.Bool // old server: never answers keepalive
	t0 := time.Unix(1000, 0)
	l := newSessionLivenessShared(t0, &seen)
	p := newLivenessPlanner(l, t0)
	l.noteKeepaliveSent(t0)
	if st := p.step(t0.Add(4*time.Second), false); st.slow {
		t.Fatal("an old server never answers: no quarantine")
	}
}

func TestQuarantineSleepLimitAndFreeze(t *testing.T) {
	var seen atomic.Bool
	seen.Store(true)
	t0 := time.Unix(1000, 0)
	l := newSessionLivenessShared(t0, &seen)
	p := newLivenessPlanner(l, t0)
	p.step(t0, true)
	l.noteKeepaliveSent(t0)
	if st := p.step(t0.Add(time.Second), true); st.slow {
		t.Fatal("sleeping: not slow after 1 s")
	}
	if st := p.step(t0.Add(2*time.Second), true); st.slow {
		t.Fatal("sleeping: not slow after 2 s")
	}
	// The process was frozen for 20 s: the time does not count.
	if st := p.step(t0.Add(22*time.Second), true); st.slow {
		t.Fatal("a frozen process must not put streams into quarantine")
	}
}

func TestStallWatch(t *testing.T) {
	var s stallWatch
	tick := 3 * time.Second
	t0 := time.Unix(1000, 0)
	up, down := int64(0), int64(0)
	s.check(t0, up, down, tick, "")
	now := t0
	step := func(du, dd int64) string {
		now = now.Add(tick)
		up += du
		down += dd
		return s.check(now, up, down, tick, "#12 нет ответа 6 с")
	}
	if l := step(5000, 20000); l != "" {
		t.Fatalf("normal traffic: %q", l)
	}
	// 9 s sending, nothing back.
	for i := 0; i < 3; i++ {
		if l := step(2000, 0); l != "" {
			t.Fatalf("during a short stall: %q", l)
		}
	}
	l := step(1000, 50000)
	if !strings.HasPrefix(l, "[ЗАМИРАНИЕ] было") || !strings.Contains(l, "#12") {
		t.Fatalf("end of the stall: %q", l)
	}
	// Idle: nothing up, nothing down — not a stall.
	for i := 0; i < 10; i++ {
		if l := step(0, 0); l != "" {
			t.Fatalf("idle: %q", l)
		}
	}
	// A WireGuard keepalive alone is not a stall.
	for i := 0; i < 10; i++ {
		if l := step(32, 0); l != "" {
			t.Fatalf("keepalive only: %q", l)
		}
	}
	step(0, 100)
	// A long stall is reported once while it goes on.
	got := 0
	for i := 0; i < 8; i++ {
		if l := step(3000, 0); strings.HasPrefix(l, "[ЗАМИРАНИЕ] уже") {
			got++
		}
	}
	if got != 1 {
		t.Fatalf("ongoing stall reported %d times", got)
	}
}

func TestFormatWorkersReport(t *testing.T) {
	line := formatWorkersReport([]workerView{
		{id: 1, rttMs: 95},
		{id: 2, rttMs: 110},
		{id: 5, rttMs: 420},
		{id: 12, slow: true, unanswered: 6 * time.Second},
	})
	for _, want := range []string{"В работе 3, в карантине 1", "мин 95", "макс 420 мс (#5)", "#12 нет ответа 6 с"} {
		if !strings.Contains(line, want) {
			t.Fatalf("%q lacks %q", line, want)
		}
	}
}

func TestFormatQuarantine(t *testing.T) {
	lines := formatQuarantine([]string{"#6 (3.0 с)", "#4 (4.0 с)"}, []string{"#5 (151 мс)"}, 16, 18)
	if len(lines) != 2 {
		t.Fatalf("lines: %q", lines)
	}
	if !strings.Contains(lines[0], "#6 (3.0 с), #4 (4.0 с)") || !strings.HasSuffix(lines[0], "в работе 16 из 18") {
		t.Fatalf("in: %q", lines[0])
	}
	if !strings.HasPrefix(lines[1], "[ПОТОКИ] Снова отвечают: #5 (151 мс)") {
		t.Fatalf("out: %q", lines[1])
	}
	if l := formatQuarantine(nil, []string{"#1 (90 мс)"}, -1, 0); len(l) != 1 || strings.Contains(l[0], "в работе") {
		t.Fatalf("unknown count: %q", l)
	}
}
