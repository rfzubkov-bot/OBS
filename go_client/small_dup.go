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
		if !d.dataCopies.take(now, dataDupPerSec) {
			return
		}
	} else if !d.copies.take(now, smallDupPerSec) {
		return
	}
	dup := getPktBuf(len(pkt))
	copy(dup, pkt)
	select {
	case d.workers[a].PrioCh <- dup:
	default:
		putPktBuf(dup)
	}
}
