package main

import (
	"strings"
	"testing"
	"time"
)

func TestLossDirections(t *testing.T) {
	var tr lossTrack
	var sum lossCount
	// 1 — дошёл; 2 — потерян к серверу; 3 — дошёл, ответ потерян; 4 — дошёл.
	sum.add(tr.next(1, 1))
	sum.add(tr.next(4, 3))
	if want := (lossCount{up: 4, upLost: 1, down: 3, downLost: 1}); sum != want {
		t.Fatalf("получено %+v, нужно %+v", sum, want)
	}
	if late := tr.next(3, 2); late != (lossCount{}) {
		t.Fatalf("опоздавший ответ посчитан: %+v", late)
	}
}

func TestLossMarkFitsSmallestKeepalive(t *testing.T) {
	pkt := make([]byte, keepaliveMinSize)
	pkt[keepaliveMinSize-1] = keepaliveProbeByte
	putLossMark(pkt, 0xFFFFFFFF, 0x1FFFF)
	if pkt[keepaliveMinSize-1] != keepaliveProbeByte {
		t.Fatal("метка затёрла признак карантина")
	}
	// Ответ старого сервера — один байт: не метка.
	if _, _, ok := readLossPong([]byte{keepaliveByte}); ok {
		t.Fatal("ответ старого сервера принят за метку")
	}
	seq, got, ok := readLossPong([]byte{0xFF, 0x4C, 0, 0, 1, 2, 0, 0, 0, 7})
	if !ok || seq != 258 || got != 7 {
		t.Fatal(seq, got, ok)
	}
}

func TestLossReport(t *testing.T) {
	var j lossJournal
	now := time.Now()
	j.report(now)
	j.note(true, lossCount{up: 200, upLost: 10, down: 190, downLost: 0})
	if s := j.report(now.Add(time.Minute)); s != "" {
		t.Fatal("рано:", s)
	}
	s := j.report(now.Add(lossReportTime))
	if !strings.Contains(s, "напрямую: к серверу 5.0% (10 из 200), от сервера 0.0% (0 из 190)") || strings.Contains(s, "VK") {
		t.Fatal(s)
	}
	if s := j.report(now.Add(2 * lossReportTime)); s != "" {
		t.Fatal("пустой отчёт:", s)
	}
}
