package main

import (
	"testing"
	"time"
)

func TestPaceBucketRefillAndDeficit(t *testing.T) {
	now := int64(1_000_000_000)
	b := newPaceBucket(now)
	if !b.canSend(1400) {
		t.Fatal("full bucket must allow a packet")
	}
	b.take(paceCapacity + 4000)
	if b.canSend(1400) {
		t.Fatal("bucket past the deficit must refuse")
	}
	// 20 ms at 500 KB/s ≈ 10 KB back.
	b.refill(now + int64(20*time.Millisecond))
	if !b.canSend(1400) {
		t.Fatalf("refill did not restore tokens: %.0f", b.tokens)
	}
	b.refill(now + int64(10*time.Second))
	if b.tokens != paceCapacity {
		t.Fatalf("tokens must cap at capacity, got %.0f", b.tokens)
	}
}

func TestPaceBucketAIMD(t *testing.T) {
	now := int64(0)
	b := newPaceBucket(now)
	if !b.congest() || b.congest() {
		t.Fatal("congest must cut once per step")
	}
	if b.rate != paceStartRate*paceDecrease {
		t.Fatalf("rate after cut = %.0f", b.rate)
	}
	// The step with the cut does not grow; the next ones do.
	now += int64(paceStepMS * time.Millisecond)
	b.refill(now)
	cut := b.rate
	if cut != paceStartRate*paceDecrease {
		t.Fatalf("step with the cut must not grow: %.0f", cut)
	}
	now += int64(10 * paceStepMS * time.Millisecond)
	b.refill(now)
	if b.rate != cut+10*paceStepBytes {
		t.Fatalf("additive increase: %.0f → %.0f", cut, b.rate)
	}
	for i := 0; i < 100; i++ {
		b.congested = false
		b.congest()
	}
	if b.rate != paceMinRate {
		t.Fatalf("rate must floor at min, got %.0f", b.rate)
	}
	b.refill(now + int64(time.Hour))
	if b.rate != paceMaxRate {
		t.Fatalf("rate must cap at max, got %.0f", b.rate)
	}
}

func TestBestWorkerPrefersTokensAndSkipsSlow(t *testing.T) {
	d := &Dispatcher{}
	now := int64(5_000_000_000)
	for i := 0; i < 3; i++ {
		d.workers = append(d.workers, &WorkerSlot{ID: i})
	}
	// Equal tokens: the next one in the circle.
	if got := d.bestWorker(1, 3, false, now); got != 1 {
		t.Fatalf("tie must keep round-robin order, got %d", got)
	}
	d.workers[1].pace.take(10_000)
	d.workers[2].pace.take(2_000)
	if got := d.bestWorker(1, 3, false, now); got != 0 {
		t.Fatalf("must pick the fullest bucket, got %d", got)
	}
	d.workers[0].Slow.Store(true)
	if got := d.bestWorker(1, 3, true, now); got != 2 {
		t.Fatalf("must skip slow worker, got %d", got)
	}
}
