package main

import (
	"context"
	"testing"
	"time"
)

func TestIdleParkCancelsAndWakes(t *testing.T) {
	c := newIdleCtl()
	ctx := context.Background()
	gctx, cancel := context.WithCancel(ctx)
	if !c.register(2, cancel) {
		t.Fatal("register refused while awake")
	}
	if !c.limitTo(1) {
		t.Fatal("park returned false")
	}
	if gctx.Err() == nil {
		t.Fatal("group context not cancelled by park")
	}
	if c.limitTo(1) {
		t.Fatal("second park must be a no-op")
	}
	done := make(chan bool, 1)
	go func() { done <- c.waitWake(ctx, 2) }()
	select {
	case <-done:
		t.Fatal("waitWake returned while parked")
	case <-time.After(50 * time.Millisecond):
	}
	if !c.limitTo(0) {
		t.Fatal("unpark returned false")
	}
	if r := <-done; !r {
		t.Fatal("waitWake must ask to restart after wake")
	}
}

func TestIdleParkNaturalEnd(t *testing.T) {
	c := newIdleCtl()
	_, cancel := context.WithCancel(context.Background())
	c.register(2, cancel)
	c.unregister(2)
	if c.waitWake(context.Background(), 2) {
		t.Fatal("group that ended by itself must not restart")
	}
}

func TestIdleParkWakeBeforeWait(t *testing.T) {
	c := newIdleCtl()
	_, cancel := context.WithCancel(context.Background())
	c.register(2, cancel)
	c.limitTo(1)
	c.limitTo(0)
	if !c.waitWake(context.Background(), 2) {
		t.Fatal("group parked and woken before waitWake must restart")
	}
}

func TestIdleParkRegisterWhileParked(t *testing.T) {
	c := newIdleCtl()
	c.limitTo(1)
	_, cancel := context.WithCancel(context.Background())
	if c.register(3, cancel) {
		t.Fatal("register must refuse while parked")
	}
	ctx, stop := context.WithCancel(context.Background())
	stop()
	if c.waitWake(ctx, 3) {
		t.Fatal("client exit must stop waiting")
	}
}

func TestIdleLimit(t *testing.T) {
	c := newIdleCtl()
	cut := map[int]bool{}
	for g := 1; g <= 4; g++ {
		c.register(g, func() { cut[g] = true })
	}
	if !c.limitTo(2) || cut[1] || cut[2] || !cut[3] || !cut[4] {
		t.Fatalf("должны остановиться группы 3 и 4: %v", cut)
	}
	c.limitTo(0)
	if !c.waitWake(context.Background(), 3) {
		t.Fatal("группа 3 должна запуститься заново")
	}
}

func TestIdleDrainBeforeStop(t *testing.T) {
	c := newIdleCtl()
	c.delay = 30 * time.Millisecond
	gctx, cancel := context.WithCancel(context.WithValue(context.Background(), drainKey{}, c.drainFlag(2)))
	c.register(2, cancel)
	c.limitTo(1)
	if gctx.Err() != nil || !isDraining(gctx) {
		t.Fatal("сначала отдаём трафик, сессию не закрываем")
	}
	c.limitTo(0)
	time.Sleep(60 * time.Millisecond)
	if gctx.Err() != nil || isDraining(gctx) {
		t.Fatal("передумали — группа работает дальше")
	}
	c.limitTo(1)
	time.Sleep(60 * time.Millisecond)
	if gctx.Err() == nil {
		t.Fatal("после паузы сессия закрывается")
	}
}
