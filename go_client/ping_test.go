package main

import (
	"testing"
	"time"
)

func TestPingReporterTakesWindowMinimum(t *testing.T) {
	pingWindowMinUs.Store(0)
	notePingSample(80 * time.Millisecond)
	notePingSample(45 * time.Millisecond)
	notePingSample(120 * time.Millisecond)
	var r pingReporter
	now := time.Now()
	if got := r.next(now); got != 45 {
		t.Fatalf("ping = %d, want 45", got)
	}
	// No new samples: keep showing the last value for a while, then drop it.
	if got := r.next(now.Add(5 * time.Second)); got != 45 {
		t.Fatalf("ping after quiet window = %d, want 45", got)
	}
	if got := r.next(now.Add(pingStaleAfter + time.Second)); got != 0 {
		t.Fatalf("stale ping = %d, want 0", got)
	}
}

func TestPongWithoutKeepaliveIsIgnored(t *testing.T) {
	pingWindowMinUs.Store(0)
	l := newSessionLiveness(time.Now())
	l.notePong(time.Now())
	if v := pingWindowMinUs.Load(); v != 0 {
		t.Fatalf("pong without a sent keepalive produced a sample: %d", v)
	}
	sent := time.Now()
	l.noteKeepaliveSent(sent)
	l.notePong(sent.Add(30 * time.Millisecond))
	if v := pingWindowMinUs.Load(); v != 30000 {
		t.Fatalf("sample = %d us, want 30000", v)
	}
	// A second pong for the same keepalive must not count again.
	pingWindowMinUs.Store(0)
	l.notePong(sent.Add(90 * time.Millisecond))
	if v := pingWindowMinUs.Load(); v != 0 {
		t.Fatalf("duplicate pong produced a sample: %d", v)
	}
}

func TestWireGuardHandshakePing(t *testing.T) {
	pingWindowMinUs.Store(0)
	wgWindowMinUs.Store(0)
	init := make([]byte, 148)
	init[0] = 1
	init[4], init[5] = 0x34, 0x12
	resp := make([]byte, 92)
	resp[0] = 2
	resp[8], resp[9] = 0x34, 0x12
	sent := time.Now()
	noteWgUp(init, sent)
	noteWgDown(resp, sent.Add(70*time.Millisecond))
	var r pingReporter
	if got := r.next(sent.Add(time.Second)); got != 70 {
		t.Fatalf("handshake ping = %d, want 70", got)
	}
	// Handshakes are rare: the value stays well past the keepalive window.
	if got := r.next(sent.Add(pingStaleAfter + 5*time.Second)); got != 70 {
		t.Fatalf("handshake ping dropped too early: %d", got)
	}
	// The same response twice must not count again.
	noteWgDown(resp, sent.Add(90*time.Millisecond))
	if v := wgWindowMinUs.Load(); v != 0 {
		t.Fatalf("duplicate response produced a sample: %d", v)
	}
}
