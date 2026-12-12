package main

import (
	"sync/atomic"
	"testing"
	"time"
)

func testIPv4(proto byte, l4 []byte) []byte {
	p := make([]byte, 20+len(l4))
	p[0] = 0x45
	p[9] = proto
	copy(p[20:], l4)
	return p
}

func TestIsSetupPacket(t *testing.T) {
	tcp := func(flags byte) []byte { h := make([]byte, 20); h[13] = flags; return testIPv4(6, h) }
	udp := func(src, dst uint16) []byte {
		h := make([]byte, 8)
		h[0], h[1], h[2], h[3] = byte(src>>8), byte(src), byte(dst>>8), byte(dst)
		return testIPv4(17, h)
	}
	cases := map[string]struct {
		p    []byte
		want bool
	}{
		"syn":       {tcp(0x02), true},
		"synack":    {tcp(0x12), true},
		"ack":       {tcp(0x10), false},
		"data":      {tcp(0x18), false},
		"dns query": {udp(40000, 53), true},
		"dns reply": {udp(53, 40000), true},
		"quic":      {udp(40000, 443), false},
		"short":     {[]byte{0x45, 0}, false},
	}
	for name, c := range cases {
		if got := isSetupPacket(c.p); got != c.want {
			t.Errorf("%s: got %v", name, got)
		}
	}
	frag := tcp(0x02)
	frag[7] = 1 // смещение фрагмента
	if isSetupPacket(frag) {
		t.Error("non-first fragment must not be treated as SYN")
	}
}

func TestBestTwoPrefersLowPingAndAnswering(t *testing.T) {
	now := time.Now()
	mk := func(rttMs int64, stuck bool) *WorkerSlot {
		l := &sessionLiveness{pongSeen: new(atomic.Bool)}
		l.rttUs.Store(rttMs * 1000)
		if stuck {
			l.unansweredSince.Store(now.Add(-3 * time.Second).UnixMilli())
		}
		return &WorkerSlot{Live: l, SendCh: make(chan []byte, 4), PrioCh: make(chan []byte, 4)}
	}
	ws := []*WorkerSlot{mk(500, false), mk(100, true), mk(120, false), mk(150, false)}
	a, b := bestTwo(ws, false, now)
	if a != 2 || b != 3 {
		t.Fatalf("got %d,%d; want 2,3 (stuck #1 last)", a, b)
	}
	ws[2].Slow.Store(true)
	if a, b = bestTwo(ws, true, now); a != 3 || b != 0 {
		t.Fatalf("skip slow: got %d,%d", a, b)
	}
	d := &Dispatcher{workers: ws}
	if !d.sendSetup(make([]byte, 60), true) || len(ws[3].PrioCh) != 1 || len(ws[0].PrioCh) != 1 {
		t.Fatal("setup packet must go to both best workers")
	}
}
