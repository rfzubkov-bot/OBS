package main

import "time"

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
)

// isSmallTCP — короткий пакет IPv4 TCP.
func isSmallTCP(pkt []byte) bool {
	return len(pkt) >= 40 && len(pkt) <= smallDupSize && pkt[0]>>4 == 4 && pkt[9] == 6
}

// copyBudget — не больше smallDupPerSec копий в секунду.
type copyBudget struct {
	second int64
	used   int
}

func (b *copyBudget) take(now time.Time) bool {
	if s := now.Unix(); s != b.second {
		b.second, b.used = s, 0
	}
	if b.used >= smallDupPerSec {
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
	if a < 0 || !d.copies.take(now) {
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
