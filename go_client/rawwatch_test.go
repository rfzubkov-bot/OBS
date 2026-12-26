package main

import (
	"context"
	"sync"
	"testing"
	"time"
)

func TestWaitAwakeSkipsFreeze(t *testing.T) {
	var mu sync.Mutex
	cur := time.Unix(0, 0)
	now := func() time.Time { mu.Lock(); defer mu.Unlock(); return cur }
	tick := make(chan time.Time)
	done := make(chan bool, 1)
	go func() { done <- waitAwake(context.Background(), tick, 10*time.Second, 3*time.Second, now) }()
	step := func(d time.Duration) bool {
		mu.Lock()
		cur = cur.Add(d)
		v := cur
		mu.Unlock()
		select {
		case tick <- v:
			return false
		case <-done:
			return true
		}
	}
	for i := 0; i < 5; i++ {
		if step(time.Second) {
			t.Fatal("finished too early")
		}
	}
	if step(4 * time.Minute) { // заморозка — не считается
		t.Fatal("freeze counted as awake time")
	}
	for i := 0; i < 3; i++ {
		if step(time.Second) {
			t.Fatal("freeze counted as awake time")
		}
	}
	for i := 0; i < 10; i++ {
		if step(time.Second) {
			return
		}
	}
	t.Fatal("never finished")
}

// Без связи (запрос настроек не ушёл) профиль не считается «без RAW».
func TestNoRawOnlyWhenServerIsSilent(t *testing.T) {
	tick := make(chan time.Time)
	close(tick)
	run := func(unanswered bool) bool {
		rawConfUnanswered.Store(unanswered)
		defer rawConfUnanswered.Store(false)
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		cur, n := time.Unix(0, 0), 0
		return serverHasNoRaw(ctx, tick, func() time.Time {
			if n++; n > 300 {
				cancel()
			}
			cur = cur.Add(time.Second)
			return cur
		})
	}
	if run(false) {
		t.Fatal("нет связи принята за сервер без RAW")
	}
	if !run(true) {
		t.Fatal("молчащий сервер не распознан")
	}
}

func TestWaitAwakeCancel(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if waitAwake(ctx, make(chan time.Time), time.Second, time.Second, time.Now) {
		t.Fatal("cancelled wait must return false")
	}
}
