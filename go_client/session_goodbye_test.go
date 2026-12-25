package main

import (
	"context"
	"net"
	"strings"
	"sync"
	"testing"
	"time"
)

// Каждый raw-поток прощается с сервером последним пакетом: сервер убирает его
// сразу, а не раздаёт в него трафик следующего сеанса до своего таймаута.
func TestEveryStreamSaysGoodbye(t *testing.T) {
	key, err := deriveWrapKey("secret")
	if err != nil {
		t.Fatal(err)
	}
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()

	var mu sync.Mutex
	last := map[string]string{} // адрес потока → первые байты его последнего пакета
	go func() {
		buf, plain := make([]byte, 2000), make([]byte, 2000)
		for {
			n, from, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			if m, err := obfsUnwrapPacket(key, buf[:n], plain); err == nil {
				mu.Lock()
				last[from.String()] = string(plain[:min(m, 20)])
				mu.Unlock()
			}
		}
	}()
	seen := func(prefix string) (n int) {
		mu.Lock()
		defer mu.Unlock()
		for _, p := range last {
			if strings.HasPrefix(p, prefix) {
				n++
			}
		}
		return n
	}

	tp := &TurnParams{WrapKey: key, ObfsMode: "unified", RawMode: true, Transport: turnTransportUDP}
	creds := &Credentials{User: "u", Pass: "p", TurnURLs: []string{startTestTURN(t)}, CacheStreamID: 100}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	stats := NewStats()
	d := NewDispatcherPendingTUN(ctx, stats)

	// Другие тесты могли его включить: поток ждал бы ответа, которого здесь нет.
	defer serverAnswersKeepalive.Store(serverAnswersKeepalive.Swap(false))

	const streams = 24
	var wg sync.WaitGroup
	for id := 1; id <= streams; id++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, _ = RunSession(ctx, tp, pc.LocalAddr().(*net.UDPAddr), d, "9000", false, nil, id, creds, "dev", "secret", stats, nil, 0)
		}()
	}
	deadline := time.Now().Add(10 * time.Second)
	for stats.ActiveConnections.Load() < streams && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	time.Sleep(200 * time.Millisecond)
	mu.Lock()
	started := len(last)
	mu.Unlock()
	if started != streams {
		t.Fatalf("потоков дошло до сервера %d из %d", started, streams)
	}
	cancel()
	stopped := make(chan struct{})
	go func() { wg.Wait(); close(stopped) }()
	select {
	case <-stopped:
	case <-time.After(3 * time.Second):
		t.Fatal("потоки не остановились за 3 с")
	}
	time.Sleep(200 * time.Millisecond)
	if n := seen("DISCONNECT_RAW:dev"); n != streams {
		t.Fatalf("попрощались %d потоков из %d", n, streams)
	}
}
