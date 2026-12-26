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
		if !b.take(now, smallDupPerSec) {
			t.Fatal("рано кончился", i)
		}
	}
	if b.take(now, smallDupPerSec) || !b.take(now.Add(time.Second), smallDupPerSec) {
		t.Fatal("предел в секунду не работает")
	}
}

func TestDataCopiesSurviveAckFlood(t *testing.T) {
	ack, data := tcpPacket(40), tcpPacket(1280)
	ack[32], data[32] = 5<<4, 5<<4
	if hasTCPData(ack) || !hasTCPData(data) || hasTCPData([]byte{0x45}) {
		t.Fatal("данные и подтверждение перепутаны")
	}
	slot := func() *WorkerSlot { return &WorkerSlot{PrioCh: make(chan []byte, 1000), SendCh: make(chan []byte, 1)} }
	d := &Dispatcher{workers: []*WorkerSlot{slot(), slot()}}
	now := time.Unix(1000, 0)
	for i := 0; i < 3*smallDupPerSec; i++ {
		d.sendCopy(ack, false, now)
	}
	d.sendCopy(data, false, now)
	if n := len(d.workers[0].PrioCh) + len(d.workers[1].PrioCh); n != smallDupPerSec+1 {
		t.Fatal("подтверждения съели копию запроса, копий:", n)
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

func TestCallCopyGoesToOtherWorker(t *testing.T) {
	slot := func() *WorkerSlot { return &WorkerSlot{PrioCh: make(chan []byte, 4), SendCh: make(chan []byte, 4)} }
	d := &Dispatcher{workers: []*WorkerSlot{slot(), slot(), slot()}}
	now := time.Unix(100, 0)
	pkt := quicTestV4(3478)
	d.pinner.send(d.workers, pkt, now.UnixMilli(), false)
	used := d.callWorker(pkt, false)
	if len(used.PrioCh) != 1 {
		t.Fatal("закреплённый поток определён неверно")
	}
	d.sendCallCopy(pkt, used, false, now)
	n := 0
	for _, w := range d.workers {
		n += len(w.PrioCh)
	}
	if len(used.PrioCh) != 1 || n != 2 {
		t.Fatal("копия звонка должна уйти в другой поток")
	}
	if isUDP(tcpPacket(60)) {
		t.Fatal("TCP принят за звонок")
	}
}
