package main

import (
	"testing"
	"time"
)

func TestPickCopyConnAvoidsUsed(t *testing.T) {
	a, b := &downlinkWorker{}, &downlinkWorker{}
	a.lastRx.Store(1000)
	b.lastRx.Store(999)
	r := &rawRouter{sessions: map[string]*rawClientSessions{"x": {workers: []*downlinkWorker{a, b}}}}
	now := time.Unix(1, 0)
	if r.pickCopyConn("x", a, now) != b || r.pickCopyConn("x", b, now) != a {
		t.Fatal("копия идёт по тому же потоку")
	}
	b.slow.Store(true)
	if r.pickCopyConn("x", a, now) != nil {
		t.Fatal("копия ушла в поток в карантине")
	}
	if r.pickCopyConn("нет", a, now) != nil {
		t.Fatal("нет сессии — нет копии")
	}
}
