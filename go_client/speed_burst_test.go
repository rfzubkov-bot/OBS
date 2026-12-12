package main

import (
	"strings"
	"testing"
	"time"
)

func TestSpeedBurstReportsPeakAndAverage(t *testing.T) {
	var b speedBurst
	t0 := time.Date(2026, 12, 12, 0, 27, 0, 0, time.Local)
	var up, down int64
	var out []string
	step := func(sec int, dDown, dUp int64) {
		down += dDown
		up += dUp
		if s := b.sample(t0.Add(time.Duration(sec)*time.Second), up, down); s != "" {
			out = append(out, s)
		}
	}
	step(0, 0, 0)
	step(1, 1000, 100) // тишина
	// 10 с скачивания: 2.5 МБ/с (20 Мбит/с), одна секунда 3.75 МБ/с (30 Мбит/с).
	for i := 2; i <= 11; i++ {
		d := int64(2_500_000)
		if i == 5 {
			d = 3_750_000
		}
		step(i, d, 50_000)
	}
	for i := 12; i <= 15; i++ {
		step(i, 1000, 100)
	}
	if len(out) != 1 {
		t.Fatalf("want one line, got %q", out)
	}
	for _, want := range []string{"00:27:01–00:27:11", "(10 с)", "↓ пик 30.0", "средн. 21.0"} {
		if !strings.Contains(out[0], want) {
			t.Fatalf("%q lacks %q", out[0], want)
		}
	}
}

func TestSpeedBurstIgnoresShortBlips(t *testing.T) {
	t0 := time.Unix(1000, 0)
	var b2 speedBurst
	b2.sample(t0, 0, 0)
	b2.sample(t0.Add(time.Second), 0, 2_000_000) // одна секунда
	for i := 2; i < 6; i++ {
		if s := b2.sample(t0.Add(time.Duration(i)*time.Second), 0, 2_000_000); s != "" {
			t.Fatalf("one-second blip logged: %s", s)
		}
	}
}
