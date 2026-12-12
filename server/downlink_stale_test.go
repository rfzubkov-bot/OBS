package main

import "testing"

// 2.2.9: прямой поток клиента закрыли белые списки — клиент ушёл на VK, а
// сервер не должен слать ответы в замолкший поток.
func TestDownlinkSkipsStaleStream(t *testing.T) {
	mk := func(rx int64) *downlinkWorker {
		w := &downlinkWorker{}
		w.lastRx.Store(rx)
		return w
	}
	dead, live := mk(1_000), mk(20_000)
	r := &rawRouter{sessions: map[string]*rawClientSessions{"10.70.0.6": {workers: []*downlinkWorker{dead, live}}}}
	for i := 0; i < 200; i++ {
		if w := r.pickDownlinkConn("10.70.0.6", 1200); w != live {
			t.Fatalf("пакет %d ушёл в замолкший поток", i)
		}
	}
	if a, b := freshestTwo([]*downlinkWorker{dead, live}); a != live || b != nil {
		t.Fatal("SYN-ACK и DNS не должны дублироваться в замолкший поток")
	}
	// Все потоки одинаково старые (простой) — шлём по всем, как раньше.
	if !downlinkUsable(mk(1_000), 5_000) {
		t.Fatal("отставание 4 с — поток в работе")
	}
}
