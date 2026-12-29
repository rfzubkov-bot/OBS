package main

import (
	"strings"
	"testing"
	"time"
)

func TestFormatStreamSpeed(t *testing.T) {
	a, b, c := &sessionLiveness{}, &sessionLiveness{}, &sessionLiveness{}
	before := map[*sessionLiveness]int64{a: 0, b: 1000, c: 500}
	after := map[*sessionLiveness]int64{a: 250_000, b: 126_000, c: 500} // 10 с: 200 и 100 кбит/с, c молчал
	got := formatStreamSpeed(10*time.Second, before, after, 0)
	if got != " · на поток ↓ средн. 150 / макс 200 кбит/с (2 потоков)" {
		t.Fatalf("%q", got)
	}
	if s := formatStreamSpeed(10*time.Second, nil, nil, 7); !strings.Contains(s, "сброшено 7") {
		t.Fatalf("%q", s)
	}
}
