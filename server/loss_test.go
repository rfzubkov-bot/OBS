package main

import (
	"encoding/binary"
	"strings"
	"testing"
	"time"
)

func markedKeepalive(seq uint32, pongs uint16) []byte {
	b := make([]byte, lossKeepaliveSz)
	b[0], b[lossMarkAt] = 0xFF, lossMark
	binary.BigEndian.PutUint32(b[lossMarkAt+1:], seq)
	binary.BigEndian.PutUint16(b[lossMarkAt+5:], pongs)
	return b
}

func TestLossPartNotNegative(t *testing.T) {
	if got, want := lossPart(-9, 201), "0.0% (0 из 201)"; got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
}

func TestLossTrackBothDirections(t *testing.T) {
	var tr lossTrack
	var sum lossCount
	feed := func(seq uint32, pongs uint16) []byte {
		pong, c, ok := tr.read(markedKeepalive(seq, pongs))
		if !ok {
			t.Fatal("метка не распознана")
		}
		sum.add(c)
		return pong
	}
	feed(1, 0) // ответ дошёл
	feed(2, 1) // ответ потерян
	// 3 потерян по дороге к серверу
	pong := feed(4, 1)
	if want := (lossCount{up: 4, upLost: 1, down: 2, downLost: 1}); sum != want {
		t.Fatalf("получено %+v, нужно %+v", sum, want)
	}
	if want := []byte{0xFF, 0x4C, 0, 0, 0, 4, 0, 0, 0, 3}; string(pong) != string(want) {
		t.Fatalf("ответ % x", pong)
	}
	feed(3, 1) // опоздавший всё-таки дошёл
	if sum.upLost != 0 {
		t.Fatalf("опоздавший остался потерянным: %+v", sum)
	}
}

func TestLossOldClientGetsOneByte(t *testing.T) {
	old := make([]byte, 30)
	for i := range old {
		old[i] = 0xFF
	}
	var tr lossTrack
	if _, _, ok := tr.read(old); ok {
		t.Fatal("keepalive старого клиента принят за новый")
	}
}

func TestLossReport(t *testing.T) {
	j := lossJournal{devices: map[string]*lossCount{}}
	now := time.Now()
	j.report(now)
	j.note("a", lossCount{up: 100, down: 100})
	j.note("b", lossCount{up: 100, upLost: 10, down: 90, downLost: 9})
	s := j.report(now.Add(lossReportTime))
	if !strings.Contains(s, "телефонов 2: к серверу 5.0% (10 из 200), от сервера 4.7% (9 из 190) | b: ") {
		t.Fatal(s)
	}
}
