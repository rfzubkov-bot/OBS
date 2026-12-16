package main

import (
	"testing"
	"time"
)

func resetFastCheck() {
	fastCheckUntil.Store(0)
	fastCheckLast.Store(0)
}

// Смена соты: поток, который перестал отвечать, снимается за ~7 с, а не 15 с.
func TestFastCheckDropsDeadFlowIn7s(t *testing.T) {
	resetFastCheck()
	defer resetFastCheck()
	s := newSim(t)
	s.run(20*time.Second, false, true)
	start := s.now.Sub(s.t0)
	if !triggerFastCheck(s.now) {
		t.Fatal("first trigger refused")
	}
	dead := s.run(time.Minute, false, false)
	if dead == 0 || dead-start > 8*time.Second {
		t.Fatalf("death after %v, want ≤ 8 s", dead-start)
	}
}

// Быстрая проверка шлёт keepalive сразу; живой поток не трогает.
func TestFastCheckKeepsLiveFlowAndProbesAtOnce(t *testing.T) {
	resetFastCheck()
	defer resetFastCheck()
	s := newSim(t)
	s.run(6*time.Second, false, true)
	at := s.now.Sub(s.t0)
	triggerFastCheck(s.now)
	if dead := s.run(30*time.Second, false, true); dead != 0 {
		t.Fatalf("live flow killed at %v", dead)
	}
	if got := s.keepalivesBetween(at, at+time.Second); got != 1 {
		t.Fatalf("keepalive right after trigger: %d, want 1", got)
	}
}

// Экран выключен: быстрая проверка не укорачивает порог 60 с.
func TestFastCheckIgnoredWhileSleeping(t *testing.T) {
	resetFastCheck()
	defer resetFastCheck()
	s := newSim(t)
	s.run(30*time.Second, true, true)
	start := s.now.Sub(s.t0)
	triggerFastCheck(s.now)
	dead := s.run(2*time.Minute, true, false)
	if dead != 0 && dead-start < 50*time.Second {
		t.Fatalf("sleeping: death after %v, want ≥ 50 s", dead-start)
	}
}

// Шквал событий одной смены соты — одна проверка; окно кончается само.
func TestFastCheckRateLimitAndExpiry(t *testing.T) {
	resetFastCheck()
	defer resetFastCheck()
	t0 := time.Unix(2_000_000, 0)
	if !triggerFastCheck(t0) || triggerFastCheck(t0.Add(3*time.Second)) {
		t.Fatal("second trigger within 10 s must be refused")
	}
	if !fastCheckActive(t0.Add(11*time.Second)) || fastCheckActive(t0.Add(13*time.Second)) {
		t.Fatal("window must last 12 s")
	}
	if !triggerFastCheck(t0.Add(11 * time.Second)) {
		t.Fatal("trigger after 10 s refused")
	}
}
