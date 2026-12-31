package main

import (
	"testing"
	"time"
)

func TestQuota(t *testing.T) {
	e := &PasswordEntry{DownBytes: 700, UpBytes: 400, QuotaBase: 100}
	if quotaExceeded(e) {
		t.Fatal("без лимита")
	}
	e.QuotaBytes = 1000
	if !quotaExceeded(e) || quotaUsed(e) != 1000 {
		t.Fatal("лимит достигнут")
	}
	e.QuotaBase = e.DownBytes + e.UpBytes // сброс
	if quotaExceeded(e) {
		t.Fatal("после сброса")
	}
}

func TestPacer(t *testing.T) {
	var p pacer
	now := time.Unix(1000, 0)
	var d time.Duration
	for range 100 {
		d = p.delay(10_000, 1_000_000, now) // 1 МБ при 1 МБ/с
	}
	if d != time.Second-pacerBurst {
		t.Fatal(d)
	}
}
