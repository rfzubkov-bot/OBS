package main

import (
	"encoding/binary"
	"time"
)

// Дублирование начала соединений (2.2.6). Журнал 12.12 00:45–00:47: потоки VK
// без нагрузки по одному замолкали на 3–4 с; SYN или запрос DNS, попавший в
// такой поток, терялся, и телефон повторял его через 1, 2, 4 с — speedtest
// «подключался» десятки секунд. Пакеты начала соединения (TCP SYN, SYN-ACK) и
// DNS (UDP порт 53) уходят сразу по двум потокам с лучшим пингом. Копия
// безопасна: повторный SYN ядро отбрасывает, второй ответ DNS игнорируется.
// Обычные данные не дублируются.

// isSetupPacket — IPv4/IPv6 TCP с флагом SYN или UDP с портом 53 (любая сторона).
func isSetupPacket(pkt []byte) bool {
	if len(pkt) < 20 {
		return false
	}
	var proto byte
	var l4 []byte
	switch pkt[0] >> 4 {
	case 4:
		ihl := int(pkt[0]&0x0f) * 4
		if ihl < 20 || len(pkt) < ihl {
			return false
		}
		// Фрагменты (кроме первого) не трогаем.
		if binary.BigEndian.Uint16(pkt[6:8])&0x1fff != 0 {
			return false
		}
		proto, l4 = pkt[9], pkt[ihl:]
	case 6:
		if len(pkt) < 40 {
			return false
		}
		proto, l4 = pkt[6], pkt[40:]
	default:
		return false
	}
	switch proto {
	case 6: // TCP
		return len(l4) >= 14 && l4[13]&0x02 != 0
	case 17: // UDP
		if len(l4) < 4 {
			return false
		}
		return binary.BigEndian.Uint16(l4[0:2]) == 53 || binary.BigEndian.Uint16(l4[2:4]) == 53
	}
	return false
}

// setupScore — чем меньше, тем лучше поток для пакета начала соединения.
// Поток, который уже секунду не отвечает на keepalive, — в конец очереди.
func setupScore(w *WorkerSlot, now time.Time) int64 {
	if w.Live == nil {
		return 1 << 40
	}
	s := w.Live.rttUs.Load()
	if s <= 0 {
		s = 500_000
	}
	if w.Live.unanswered(now) > time.Second {
		s += 10_000_000
	}
	return s
}

// bestTwo — два разных здоровых потока с лучшим пингом (второй = -1, если поток один).
func bestTwo(workers []*WorkerSlot, skipSlow bool, now time.Time) (int, int) {
	a, b := -1, -1
	var sa, sb int64
	for i, w := range workers {
		if skipSlow && w.Slow.Load() {
			continue
		}
		s := setupScore(w, now)
		switch {
		case a < 0 || s < sa:
			b, sb = a, sa
			a, sa = i, s
		case b < 0 || s < sb:
			b, sb = i, s
		}
	}
	return a, b
}

// sendSetup отправляет пакет начала соединения по двум лучшим потокам (под d.mu).
// false — не вышло ни в один, пакет остаётся вызывающему.
func (d *Dispatcher) sendSetup(pkt []byte, skipSlow bool) bool {
	a, b := bestTwo(d.workers, skipSlow, time.Now())
	if a < 0 {
		return false
	}
	trySend := func(w *WorkerSlot, p []byte) bool {
		select {
		case w.PrioCh <- p:
			return true
		default:
		}
		select {
		case w.SendCh <- p:
			return true
		default:
			return false
		}
	}
	sentA := trySend(d.workers[a], pkt)
	if b < 0 {
		return sentA
	}
	if !sentA {
		// Первый поток переполнен — пакет целиком во второй.
		return trySend(d.workers[b], pkt)
	}
	dup := getPktBuf(len(pkt))
	copy(dup, pkt)
	if !trySend(d.workers[b], dup) {
		putPktBuf(dup)
	}
	return true
}
