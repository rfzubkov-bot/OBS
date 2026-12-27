package main

import (
	"encoding/binary"
	"time"
)

// Копии мелких пакетов (2.2.49). Журнал 25.12: теряется 3–10 % пакетов. Потеря
// одного короткого запроса или подтверждения останавливает соединение до
// повтора, потеря в большом файле почти незаметна. Поэтому мелкий пакет TCP
// уходит обычным путём, а копия — по другому живому потоку. Лишнюю копию TCP на
// приёме отбрасывает. Начало соединения и DNS дублируются отдельно с 2.2.6.
const (
	smallDupSize = 600
	// smallDupPerSec — при загрузке файла подтверждений тысячи в секунду, и
	// потеря одного ничего не меняет: дальше этого числа копий нет.
	smallDupPerSec = 100
	// dataDupPerSec — пакеты с данными (2.2.54): запросы, начало TLS, отправка
	// файлов. Свой предел, чтобы его не съедали подтверждения; это до ~2 Мбит/с.
	dataDupPerSec = 200
	// dataDupLossPerSec — то же при потерях к серверу выше 3 % (2.2.59): до ~10 Мбит/с.
	// Журналы 27.12: теряется 3–13 % отправки, видео и файлы уходят медленно.
	dataDupLossPerSec = 1000
	// callDupPerSec — пакеты UDP (2.2.57): голос — 50 в секунду, видеозвонок — до
	// ~200. Повтора у звонка нет: потерянный пакет слышен как провал. Лишнюю копию
	// отбрасывает само приложение (защита SRTP от повторов).
	callDupPerSec = 250
)

// hasTCPData — пакет IPv4 TCP, в котором есть данные, а не только подтверждение.
func hasTCPData(pkt []byte) bool {
	if len(pkt) < 40 || pkt[0]>>4 != 4 || pkt[9] != 6 {
		return false
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl+20 || binary.BigEndian.Uint16(pkt[6:8])&0x1fff != 0 {
		return false
	}
	return len(pkt) > ihl+int(pkt[ihl+12]>>4)*4
}

// isSmallTCP — короткий пакет IPv4 TCP.
func isSmallTCP(pkt []byte) bool {
	return len(pkt) >= 40 && len(pkt) <= smallDupSize && pkt[0]>>4 == 4 && pkt[9] == 6
}

// copyBudget — не больше limit копий в секунду.
type copyBudget struct {
	second int64
	used   int
}

func (b *copyBudget) take(now time.Time, limit int) bool {
	if s := now.Unix(); s != b.second {
		b.second, b.used = s, 0
	}
	if b.used >= limit {
		return false
	}
	b.used++
	return true
}

// sendCopy ставит копию в приоритетную очередь лучшего потока, кроме текущего
// (под d.mu). Очередь полна — копии нет, оригинал идёт своим путём.
func (d *Dispatcher) sendCopy(pkt []byte, skipSlow bool, now time.Time) {
	nw := len(d.workers)
	if nw < 2 {
		return
	}
	a, b := bestTwo(d.workers, skipSlow, now)
	if a == d.healthyFrom(d.rrIndex%nw, nw, skipSlow) {
		a = b
	}
	if a < 0 {
		return
	}
	if hasTCPData(pkt) {
		if !d.dataCopies.take(now, losses.dataDupLimit(d.activeDirect)) {
			return
		}
	} else if !d.copies.take(now, smallDupPerSec) {
		return
	}
	putCopy(d.workers[a], pkt)
}

func putCopy(w *WorkerSlot, pkt []byte) {
	dup := getPktBuf(len(pkt))
	copy(dup, pkt)
	select {
	case w.PrioCh <- dup:
	default:
		putPktBuf(dup)
	}
}

// sendCallCopy — копия пакета звонка (UDP) по другому потоку, под d.mu. used —
// поток, по которому ушёл оригинал.
func (d *Dispatcher) sendCallCopy(pkt []byte, used *WorkerSlot, skipSlow bool, now time.Time) {
	if len(d.workers) < 2 {
		return
	}
	a, b := bestTwo(d.workers, skipSlow, now)
	if a >= 0 && d.workers[a] == used {
		a = b
	}
	if a < 0 || !d.callCopies.take(now, callDupPerSec) {
		return
	}
	putCopy(d.workers[a], pkt)
}

// isUDP — пакет IPv4 UDP.
func isUDP(pkt []byte) bool { return len(pkt) >= 28 && pkt[0]>>4 == 4 && pkt[9] == 17 }

// callWorker — поток, по которому пойдёт пакет UDP: закреплённый или текущий.
func (d *Dispatcher) callWorker(pkt []byte, skipSlow bool) *WorkerSlot {
	if len(pkt) <= pinnedUDPMax {
		if k, ok := parseUDPFlowKey(pkt); ok {
			if f := d.pinner.flows[k]; f != nil {
				return f.worker
			}
		}
	}
	nw := len(d.workers)
	return d.workers[d.healthyFrom(d.rrIndex%nw, nw, skipSlow)]
}
