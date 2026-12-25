package main

import (
	"testing"
	"time"
)

func tcpPacket(size int) []byte {
	p := make([]byte, size)
	p[0], p[9] = 0x45, 6
	return p
}

func TestIsSmallTCP(t *testing.T) {
	udp := tcpPacket(100)
	udp[9] = 17
	for name, c := range map[string]struct {
		pkt  []byte
		want bool
	}{
		"подтверждение": {tcpPacket(40), true},
		"запрос":        {tcpPacket(smallDupSize), true},
		"данные файла":  {tcpPacket(smallDupSize + 1), false},
		"UDP":           {udp, false},
		"обрывок":       {[]byte{0x45}, false},
	} {
		if isSmallTCP(c.pkt) != c.want {
			t.Error(name)
		}
	}
}

func TestCopyBudget(t *testing.T) {
	var b copyBudget
	now := time.Unix(1000, 0)
	for i := 0; i < smallDupPerSec; i++ {
		if !b.take(now) {
			t.Fatal("рано кончился", i)
		}
	}
	if b.take(now) || !b.take(now.Add(time.Second)) {
		t.Fatal("предел в секунду не работает")
	}
}

func TestSendCopyGoesToOtherWorker(t *testing.T) {
	slot := func() *WorkerSlot { return &WorkerSlot{PrioCh: make(chan []byte, 1), SendCh: make(chan []byte, 1)} }
	d := &Dispatcher{workers: []*WorkerSlot{slot(), slot()}}
	for cur := 0; cur < 2; cur++ {
		d.rrIndex = cur
		d.sendCopy(tcpPacket(60), false, time.Unix(int64(cur), 0))
		if len(d.workers[cur].PrioCh) != 0 || len(d.workers[1-cur].PrioCh) != 1 {
			t.Fatal("копия ушла не в другой поток, текущий", cur)
		}
		<-d.workers[1-cur].PrioCh
	}
	d.workers = d.workers[:1]
	d.rrIndex = 0
	d.sendCopy(tcpPacket(60), false, time.Unix(9, 0))
	if len(d.workers[0].PrioCh) != 0 {
		t.Fatal("единственный поток получил копию")
	}
}
