package main

import (
	"testing"
	"time"
)

func TestDirectRouteOffDuringWhitelist(t *testing.T) {
	defer whitelistMode.Store(false)
	d := &Dispatcher{}
	r := newDirectRoute(d)
	r.fails, r.holdUntil = 3, time.Now().Add(time.Hour)
	d.useDirect = true
	if !setWhitelistMode(true) || setWhitelistMode(true) {
		t.Fatal("setWhitelistMode should report only real changes")
	}
	r.step(time.Now())
	if d.useDirect {
		t.Fatal("direct route must be off while whitelist is on")
	}
	if r.fails != 0 || !r.holdUntil.IsZero() {
		t.Fatal("whitelist must not count as a direct-route failure")
	}
	setWhitelistMode(false)
	if whitelistMode.Load() {
		t.Fatal("whitelist flag should be cleared")
	}
}
