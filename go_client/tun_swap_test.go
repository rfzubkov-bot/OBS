package main

import (
	"context"
	"os"
	"testing"
	"time"
)

// Подмена TUN: пакеты идут через новый, старое чтение завершается, потоки те же.
func TestSwapTUN(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	d := NewDispatcherPendingTUN(ctx, &Stats{})
	w := &WorkerSlot{ID: 1, SendCh: make(chan []byte, 8), PrioCh: make(chan []byte, 8)}
	d.Register(w)

	pkt := make([]byte, 1200) // IPv4 TCP с данными
	pkt[0], pkt[9], pkt[32] = 0x45, 6, 0x50
	recv := func(what string) {
		t.Helper()
		select {
		case <-w.SendCh:
		case <-w.PrioCh:
		case <-time.After(2 * time.Second):
			t.Fatalf("%s: пакет не дошёл до потока", what)
		}
	}

	r1, w1, _ := os.Pipe()
	d.AttachTUN(r1)
	w1.Write(pkt)
	recv("старый TUN")

	r2, w2, _ := os.Pipe()
	d.SwapTUN(r2)
	w1.Close()
	w2.Write(pkt)
	recv("новый TUN")

	// Запись тоже идёт в новый TUN.
	r3, w3, _ := os.Pipe()
	d.SwapTUN(w3)
	w2.Close()
	d.ReturnCh <- append(getPktBuf(0), pkt...)
	buf := make([]byte, 2000)
	r3.SetReadDeadline(time.Now().Add(2 * time.Second))
	if n, err := r3.Read(buf); err != nil || n != len(pkt) {
		t.Fatalf("запись в новый TUN: n=%d err=%v", n, err)
	}
	if len(d.workers) != 1 {
		t.Fatalf("потоков %d, нужно 1", len(d.workers))
	}
}
