package main

import (
	"context"
	"sync/atomic"
	"testing"
	"time"
)

func TestWaitRouteBlocksUntilNetworkBack(t *testing.T) {
	saved := routeAvailable
	defer func() { routeAvailable = saved }()
	var up atomic.Bool
	routeAvailable = func() bool { return up.Load() }

	done := make(chan bool, 1)
	go func() { done <- waitRoute(context.Background()) }()
	select {
	case <-done:
		t.Fatal("ожидание закончилось без сети")
	case <-time.After(1500 * time.Millisecond):
	}
	up.Store(true)
	select {
	case ok := <-done:
		if !ok {
			t.Fatal("false при вернувшейся сети")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("сеть вернулась, а ожидание не закончилось")
	}
	if netWaiting.Load() != 0 {
		t.Fatal("счётчик ожидающих не обнулился")
	}
}

func TestWaitRouteStopsOnCancel(t *testing.T) {
	saved := routeAvailable
	defer func() { routeAvailable = saved }()
	routeAvailable = func() bool { return false }
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	if waitRoute(ctx) {
		t.Fatal("true после остановки")
	}
}
