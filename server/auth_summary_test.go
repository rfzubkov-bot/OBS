package main

import (
	"strings"
	"testing"
	"time"
)

func TestAuthRejectSummary(t *testing.T) {
	var lines []string
	a := &authRejectSummary{out: func(s string) { lines = append(lines, s) }, interval: time.Hour, started: true}
	a.note("неверный пароль", "dev1", "[WG] Отказ (неверный пароль) от dev1")
	for i := 0; i < 5; i++ {
		a.note("неверный пароль", "dev1", "x")
	}
	a.note("неверный пароль", "dev2", "x")
	if len(lines) != 1 || !strings.Contains(lines[0], "dev1") {
		t.Fatalf("первая строка сразу, остальные копятся: %q", lines)
	}
	a.flush()
	if len(lines) != 2 {
		t.Fatalf("ждали сводку: %q", lines)
	}
	if !strings.Contains(lines[1], "ещё 6") || !strings.Contains(lines[1], "dev1 ×5") || !strings.Contains(lines[1], "dev2 ×1") {
		t.Fatalf("сводка: %q", lines[1])
	}
	a.flush()
	if len(lines) != 2 {
		t.Fatalf("пустое окно не пишется: %q", lines)
	}
	a.note("неверный пароль", "dev3", "first again")
	if lines[len(lines)-1] != "first again" {
		t.Fatalf("в новом окне первая строка снова сразу: %q", lines)
	}
}
