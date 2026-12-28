package main

import (
	"encoding/binary"
	"strings"
	"testing"
	"time"
)

func smoothPkt(up bool, port uint16, seq uint32, size int) []byte {
	p := make([]byte, 40+size)
	p[0], p[9], p[32] = 0x45, 6, 0x50
	src, dst, sp, dp := p[12:16], p[16:20], port, uint16(443)
	if !up {
		src, dst, sp, dp = dst, src, dp, sp
	}
	copy(src, []byte{127, 0, 0, 1})
	copy(dst, []byte{127, 0, 0, 2})
	binary.BigEndian.PutUint16(p[20:], sp)
	binary.BigEndian.PutUint16(p[22:], dp)
	binary.BigEndian.PutUint32(p[24:], seq)
	return p
}

func TestSmoothCountsWaitsAndRepeats(t *testing.T) {
	j := &smoothJournal{flows: map[smoothKey]*smoothFlow{}}
	now := time.Unix(1_000_000, 0)
	j.report(now, 0)

	// Запрос повторён, ответ через 4 с; ответ — пять пакетов.
	j.up(smoothPkt(true, 1000, 1, 500), now)
	j.up(smoothPkt(true, 1000, 1, 500), now.Add(time.Second))
	// Пакеты 10, 12, 11 (не по порядку), 12 (копия), 13 (повтор первых данных).
	for _, p := range []struct {
		id  uint16
		seq uint32
	}{{10, 1}, {12, 2401}, {11, 1201}, {12, 2401}, {13, 1}} {
		pkt := smoothPkt(false, 1000, p.seq, 1200)
		binary.BigEndian.PutUint16(pkt[4:], p.id)
		j.down(pkt, now.Add(4*time.Second))
	}
	// Быстрый ответ, номера байтов переходят через ноль.
	j.up(smoothPkt(true, 1001, 0xffffff00, 500), now)
	j.up(smoothPkt(true, 1001, 244, 500), now)
	j.down(smoothPkt(false, 1001, 1, 0), now.Add(100*time.Millisecond))
	// Без ответа.
	j.up(smoothPkt(true, 1002, 1, 500), now)
	j.dropDown.Add(2)

	got := j.report(now.Add(smoothReportTime), 7)
	want := "ответов 2, дольше 1 с: 1, дольше 3 с: 1, без ответа: 1, самый долгий 4.0 с" +
		" | повторы: к серверу 1 из 5, от сервера 1 из 5 | от сервера не по порядку 1, копий 1 | не поместилось в очередь: к серверу 7, от сервера 2"
	if !strings.HasSuffix(got, want) {
		t.Fatalf("получено %q", got)
	}
	if again := j.report(now.Add(2*smoothReportTime), 7); again != "" {
		t.Fatalf("без запросов строки быть не должно: %q", again)
	}
}
