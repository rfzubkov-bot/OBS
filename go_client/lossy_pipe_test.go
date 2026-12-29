package main

import (
	"errors"
	"os"
	"testing"
	"time"
)

func TestLossyPipeDropsOverLimit(t *testing.T) {
	a, b := newLossyPipe(1000)
	before := lossyPipeDrops.Load()
	pkt := make([]byte, 400)
	for i := 0; i < 5; i++ {
		if _, err := a.Write(pkt); err != nil {
			t.Fatal(err)
		}
	}
	if got := lossyPipeDrops.Load() - before; got != 3 {
		t.Fatalf("отброшено %d, ждали 3", got)
	}
	buf := make([]byte, 1500)
	for i := 0; i < 2; i++ {
		if n, err := b.Read(buf); err != nil || n != 400 {
			t.Fatalf("чтение %d: n=%d err=%v", i, n, err)
		}
	}
	// Большой пакет в пустую очередь проходит всегда.
	if _, err := b.Write(make([]byte, 1400)); err != nil {
		t.Fatal(err)
	}
	if n, _ := a.Read(buf); n != 1400 {
		t.Fatalf("n=%d", n)
	}
}

func TestLossyPipeDeadlineAndClose(t *testing.T) {
	a, b := newLossyPipe(1000)
	_ = b.SetReadDeadline(time.Now().Add(30 * time.Millisecond))
	_, err := b.Read(make([]byte, 10))
	if !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("ждали тайм-аут, получили %v", err)
	}
	_ = b.SetReadDeadline(time.Time{})
	done := make(chan error)
	go func() { _, err := b.Read(make([]byte, 10)); done <- err }()
	time.Sleep(20 * time.Millisecond)
	a.Close()
	if err := <-done; err == nil {
		t.Fatal("чтение после закрытия без ошибки")
	}
}
