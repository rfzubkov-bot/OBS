package main

import (
	"context"
	"testing"
	"time"
)

func TestIdleParkCancelsAndWakes(t *testing.T) {
	c := &idleCtl{cancels: map[int]context.CancelFunc{}}
	ctx := context.Background()
	gctx, cancel := context.WithCancel(ctx)
	gen, ok := c.register(2, cancel)
	if !ok {
		t.Fatal("register refused while awake")
	}
	if !c.park() {
		t.Fatal("park returned false")
	}
	if gctx.Err() == nil {
		t.Fatal("group context not cancelled by park")
	}
	if c.park() {
		t.Fatal("second park must be a no-op")
	}
	done := make(chan bool, 1)
	go func() { done <- c.waitWake(ctx, gen) }()
	select {
	case <-done:
		t.Fatal("waitWake returned while parked")
	case <-time.After(50 * time.Millisecond):
	}
	if !c.unpark() {
		t.Fatal("unpark returned false")
	}
	if r := <-done; !r {
		t.Fatal("waitWake must ask to restart after wake")
	}
}

func TestIdleParkNaturalEnd(t *testing.T) {
	c := &idleCtl{cancels: map[int]context.CancelFunc{}}
	_, cancel := context.WithCancel(context.Background())
	gen, _ := c.register(2, cancel)
	c.unregister(2)
	if c.waitWake(context.Background(), gen) {
		t.Fatal("group that ended by itself must not restart")
	}
}

func TestIdleParkWakeBeforeWait(t *testing.T) {
	c := &idleCtl{cancels: map[int]context.CancelFunc{}}
	_, cancel := context.WithCancel(context.Background())
	gen, _ := c.register(2, cancel)
	c.park()
	c.unpark()
	if !c.waitWake(context.Background(), gen) {
		t.Fatal("group parked and woken before waitWake must restart")
	}
}

func TestIdleParkRegisterWhileParked(t *testing.T) {
	c := &idleCtl{cancels: map[int]context.CancelFunc{}}
	c.park()
	_, cancel := context.WithCancel(context.Background())
	gen, ok := c.register(3, cancel)
	if ok {
		t.Fatal("register must refuse while parked")
	}
	ctx, stop := context.WithCancel(context.Background())
	stop()
	if c.waitWake(ctx, gen) {
		t.Fatal("client exit must stop waiting")
	}
}
