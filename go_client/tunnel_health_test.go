package main

import (
	"errors"
	"strings"
	"testing"
	"time"
)

func TestMassDropNeedsHalfWithinWindow(t *testing.T) {
	h := &tunnelHealth{}
	h.setTotal(18)
	t0 := time.Unix(1000, 0)
	e0 := credsEpoch.Load()
	for i := 0; i < 8; i++ {
		h.noteDeath(t0.Add(time.Duration(i)*100*time.Millisecond), "a:19302", 1)
	}
	if credsEpoch.Load() != e0 || h.takeDropReport(t0.Add(5*time.Second)) != "" {
		t.Fatal("8 of 18 is not a mass drop")
	}
	h.noteDeath(t0.Add(900*time.Millisecond), "b:19302", 2)
	if credsEpoch.Load() != e0+1 {
		t.Fatal("a mass drop asks for fresh creds at once")
	}
	// Остальные потоки падают следом — итог считается за всё окно.
	for i := 0; i < 9; i++ {
		h.noteDeath(t0.Add(time.Second+time.Duration(i)*100*time.Millisecond), "b:19302", 2)
	}
	if l := h.takeDropReport(t0.Add(2 * time.Second)); l != "" {
		t.Fatalf("report waits for the window to close: %q", l)
	}
	l := h.takeDropReport(t0.Add(4 * time.Second))
	if !strings.HasPrefix(l, "[ОБРЫВ ВСЕХ]") || !strings.Contains(l, "18 из 18") ||
		!strings.Contains(l, "a:19302 ×8") || !strings.Contains(l, "группы: #1 ×8, #2 ×10") {
		t.Fatalf("final report: %q", l)
	}
	if h.takeDropReport(t0.Add(5*time.Second)) != "" {
		t.Fatal("reported once")
	}
	if !h.recovering(t0.Add(2 * time.Second)) {
		t.Fatal("right after a mass drop: reconnect in waves")
	}
	h.noteReady()
	h.noteReady()
	if h.recovering(t0.Add(3 * time.Second)) {
		t.Fatal("the first wave is up: the rest may go")
	}
	for i := 0; i < 10; i++ {
		h.noteDeath(t0.Add(30*time.Second+time.Duration(i)*10*time.Millisecond), "a", 1)
	}
	if credsEpoch.Load() != e0+1 || h.takeDropReport(t0.Add(40*time.Second)) != "" {
		t.Fatal("second drop within a minute: no new creds")
	}
}

func TestSpreadDeathsAreNotMassDrop(t *testing.T) {
	h := &tunnelHealth{}
	h.setTotal(18)
	t0 := time.Unix(1000, 0)
	e0 := credsEpoch.Load()
	for i := 0; i < 18; i++ {
		h.noteDeath(t0.Add(time.Duration(i)*2*time.Second), "a", 1)
	}
	if credsEpoch.Load() != e0 {
		t.Fatal("one death every 2 s is not a mass drop")
	}
}

func TestClassifyErr(t *testing.T) {
	cases := map[string]errKind{
		"подключение TURN TCP: dial tcp 91.231.135.183:19302: i/o timeout": errDial,
		"SERVER_SILENT: VK выдал relay, а сервер не ответил за 5 с":        errServerSilent,
		"поток не отвечает 15 с":                                           errOther,
		"TURN квота: 486":                                                  errOther,
	}
	for s, want := range cases {
		if got := classifyErr(errors.New(s)); got != want {
			t.Errorf("%q: got %v, want %v", s, got, want)
		}
	}
}

func slowAll(n int) []workerView {
	ws := make([]workerView, n)
	for i := range ws {
		ws[i] = workerView{id: i + 1, slow: true}
	}
	return ws
}

func answering(n, total int) []workerView {
	ws := slowAll(total)
	for i := 0; i < n; i++ {
		ws[i].slow = false
		ws[i].rttMs = 100
	}
	return ws
}

func TestStallAllSlowResetsAndBacksOff(t *testing.T) {
	h := &tunnelHealth{}
	h.setTotal(18)
	t0 := time.Unix(1000, 0)
	if l, r := h.checkStall(t0, slowAll(18), false); l != "" || r {
		t.Fatal("first tick only starts the clock")
	}
	if l, r := h.checkStall(t0.Add(6*time.Second), slowAll(18), false); l != "" || r {
		t.Fatal("6 s is not yet a stall")
	}
	h.noteError(t0.Add(9*time.Second), errors.New("dial tcp 1.2.3.4:19302: i/o timeout"))
	l, r := h.checkStall(t0.Add(12*time.Second), slowAll(18), true)
	if !r || !strings.Contains(l, "пропал интернет") || !strings.Contains(l, "не дожидаясь 60 с") {
		t.Fatalf("stall with dial errors: %q %v", l, r)
	}
	// После сброса потоки подключились (READY), но сервер молчит: не «снова работает».
	fresh := make([]workerView, 18)
	for i := range fresh {
		fresh[i] = workerView{id: i + 1}
	}
	if l, _ := h.checkStall(t0.Add(15*time.Second), fresh, true); l != "" {
		t.Fatalf("READY without answers is not recovery: %q", l)
	}
	// Снова все в карантине — второй сброс не раньше чем через 30 с.
	if _, r := h.checkStall(t0.Add(24*time.Second), slowAll(18), true); r {
		t.Fatal("next reset only after 30 s")
	}
	if _, r := h.checkStall(t0.Add(36*time.Second), slowAll(18), true); r {
		t.Fatal("still within 30 s")
	}
	if _, r := h.checkStall(t0.Add(43*time.Second), slowAll(18), true); !r {
		t.Fatal("still stalled after 30 s: reset again")
	}
	if _, r := h.checkStall(t0.Add(80*time.Second), slowAll(18), true); r {
		t.Fatal("second backoff is 60 s")
	}
	// Два потока из 18 отвечают — ещё не работает.
	if l, _ := h.checkStall(t0.Add(90*time.Second), answering(2, 18), true); l != "" {
		t.Fatalf("2 of 18: %q", l)
	}
	h.checkStall(t0.Add(93*time.Second), answering(9, 18), true)
	if l, _ := h.checkStall(t0.Add(99*time.Second), answering(9, 18), true); l != "" {
		t.Fatalf("half answers only 6 s: %q", l)
	}
	l, _ = h.checkStall(t0.Add(104*time.Second), answering(9, 18), true)
	if !strings.HasPrefix(l, "[ТУННЕЛЬ] Снова работает") || !strings.Contains(l, "отвечают 9 из 18") {
		t.Fatalf("half answers 10 s: %q", l)
	}
	if h.stallBackoff == 0 {
		t.Fatal("backoff is kept until 2 min of normal work")
	}
	h.checkStall(t0.Add(230*time.Second), answering(18, 18), true)
	if h.stallBackoff != 0 {
		t.Fatal("2 min of normal work: backoff forgotten")
	}
}

func TestStallEmptyServerSilent(t *testing.T) {
	h := &tunnelHealth{}
	t0 := time.Unix(1000, 0)
	h.setTotal(18)
	if l, _ := h.checkStall(t0.Add(20*time.Second), nil, false); l != "" {
		t.Fatal("no streams and no errors: still connecting")
	}
	for i := 0; i < 4; i++ {
		h.noteError(t0.Add(time.Duration(21+i)*time.Second), errors.New("SERVER_SILENT: VK выдал relay, а сервер не ответил за 5 с"))
	}
	h.checkStall(t0.Add(25*time.Second), nil, false)
	l, r := h.checkStall(t0.Add(36*time.Second), nil, false)
	if r || !strings.Contains(l, "Сервер не отвечает: VK выдаёт relay") || !strings.HasPrefix(l, "[ТУННЕЛЬ] Нет ни одного рабочего потока") {
		t.Fatalf("empty tunnel, server silent: %q %v", l, r)
	}
}

func TestHandshakeTimeoutFor(t *testing.T) {
	if handshakeTimeoutFor(0) != dtlsHandshakeTimeout || handshakeTimeoutFor(1) != 8*time.Second ||
		handshakeTimeoutFor(2) != 8*time.Second || handshakeTimeoutFor(3) != dtlsHandshakeTimeout {
		t.Fatal("20 s first, 8 s on the first two retries, 20 s after that")
	}
}
