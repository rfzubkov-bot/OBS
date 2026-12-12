package main

import (
	"strings"
	"sync"
	"testing"
	"time"
)

func TestErrCoalescerMergesSameError(t *testing.T) {
	var mu sync.Mutex
	var lines []string
	c := &errCoalescer{window: 50 * time.Millisecond, out: func(s string) { mu.Lock(); lines = append(lines, s); mu.Unlock() }}
	c.add(5, 1, "поток не отвечает 252 с")
	c.add(2, 1, "поток не отвечает 249 с")
	c.add(9, 1, "поток не отвечает 253 с")
	c.add(4, 1, "другая ошибка")
	time.Sleep(150 * time.Millisecond)
	mu.Lock()
	defer mu.Unlock()
	if len(lines) != 2 {
		t.Fatalf("ждали 2 строки, получили %d: %q", len(lines), lines)
	}
	joined := strings.Join(lines, "\n")
	if !strings.Contains(joined, "у 3 потоков: поток не отвечает 249–253 с — #2, #5, #9") {
		t.Fatalf("нет сводной строки: %q", joined)
	}
	if !strings.Contains(joined, "[ВОРКЕР #4] Ошибка (попытка 1): другая ошибка") {
		t.Fatalf("одиночная ошибка должна остаться как была: %q", joined)
	}
}

func TestErrCoalescerKeepsAddresses(t *testing.T) {
	var mu sync.Mutex
	var lines []string
	c := &errCoalescer{window: 50 * time.Millisecond, out: func(s string) { mu.Lock(); lines = append(lines, s); mu.Unlock() }}
	// Журнал 11.12, 18:13: смена сети, потоки пишут в разные адреса VK.
	c.add(1, 1, "transport writer: write udp 10.219.213.180:41406->95.163.34.163:19302: write: network is unreachable")
	c.add(2, 1, "transport writer: write udp 10.219.213.180:53208->193.203.43.2:19302: write: network is unreachable")
	c.add(6, 1, "transport writer: write udp 10.219.213.180:51251->95.163.34.158:19302: write: network is unreachable")
	c.add(9, 1, "transport writer: write udp 10.219.213.180:32818->193.203.43.32:19302: write: network is unreachable")
	c.add(3, 2, "подключение TURN TCP: dial tcp 91.231.135.179:19302: i/o timeout")
	c.add(4, 2, "подключение TURN TCP: dial tcp 91.231.135.179:19302: i/o timeout")
	time.Sleep(150 * time.Millisecond)
	mu.Lock()
	defer mu.Unlock()
	joined := strings.Join(lines, "\n")
	if len(lines) != 2 {
		t.Fatalf("ждали 2 строки, получили %d: %q", len(lines), lines)
	}
	want := "у 4 потоков: transport writer: write udp 10.219.213.180->95.163.34.163:19302, 193.203.43.2:19302 и ещё 2: write: network is unreachable — #1, #2, #6, #9"
	if !strings.Contains(joined, want) {
		t.Fatalf("адреса испорчены:\n%s\nждали: %s", joined, want)
	}
	if !strings.Contains(joined, "у 2 потоков: подключение TURN TCP: dial tcp 91.231.135.179:19302: i/o timeout — #3, #4") {
		t.Fatalf("одинаковый адрес должен остаться как есть: %s", joined)
	}
	if strings.Contains(joined, "–") {
		t.Fatalf("в адресах не должно быть диапазонов: %s", joined)
	}
}
