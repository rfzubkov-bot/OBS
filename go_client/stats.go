package main

import (
	"fmt"
	"log"
	"sync/atomic"
	"time"
)

type Stats struct {
	TotalBytesUp      atomic.Int64
	TotalBytesDown    atomic.Int64
	ActiveConnections atomic.Int32
	// 2.2.71: активные потоки по транспорту — для карточки «Время в сети» на главной.
	ActiveTCP, ActiveUDP, ActiveDirect atomic.Int32
}

// addActive считает поток активным (d=1) или нет (d=-1), в общем счёте и по транспорту.
// addActive считает поток по его собственному транспорту (3.0.1): в режиме
// «TCP + UDP» потоки чередуются, а прямые потоки к серверу идут без VK.
func (s *Stats) addActive(kind string, d int32) {
	s.ActiveConnections.Add(d)
	switch kind {
	case "direct":
		s.ActiveDirect.Add(d)
	case turnTransportTCP:
		s.ActiveTCP.Add(d)
	default:
		s.ActiveUDP.Add(d)
	}
}

// streamKind — «direct», «tcp» или «udp» для потока sessionID.
func streamKind(tp *TurnParams, sessionID int) string {
	if tp.Direct {
		return "direct"
	}
	return sessionTurnTransport(tp.Transport, sessionID)
}

// streamsPart — хвост строки [СТАТИСТИКА]: потоки TCP/UDP и потери к серверу.
// Дописывается в конец: старые разборщики строки его не видят.
func (s *Stats) streamsPart() string {
	part := fmt.Sprintf(" | TCP: %d | UDP: %d", s.ActiveTCP.Load(), s.ActiveUDP.Load())
	if n := s.ActiveDirect.Load(); n > 0 {
		part += fmt.Sprintf(" | Прямых: %d", n)
	}
	if p, ok := losses.recentPercent(); ok {
		part += fmt.Sprintf(" | Потери: %.1f%%", p)
	}
	if turnSplitEnabled {
		part += fmt.Sprintf(" | Дробление: %d", turnSplitCount.Load())
	}
	return part
}

// liveStats — статистика текущего запуска для отчёта серверу (netReporter).
var liveStats atomic.Pointer[Stats]

func NewStats() *Stats {
	s := &Stats{}
	liveStats.Store(s)
	return s
}

const (
	statsReportSleep    = 30 * time.Second
	statsBurstTickSleep = 5 * time.Second
)

func (s *Stats) RunLoop(shutdown <-chan struct{}) {
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	var ping pingReporter
	var silence wgSilenceWatch
	var journal workersJournal
	var burst speedBurst
	sec := time.NewTicker(time.Second)
	defer sec.Stop()
	// 2.2.22: экран выключен (lowPowerMode) — строка [СТАТИСТИКА] раз в 30 с,
	// замер скорости раз в 5 с: каждая строка будит приложение.
	secSlow := false
	var lastReport time.Time

	for {
		select {
		case <-shutdown:
			return
		case now := <-sec.C:
			if slow := lowPowerMode.Load(); slow != secSlow {
				secSlow = slow
				if slow {
					sec.Reset(statsBurstTickSleep)
				} else {
					sec.Reset(time.Second)
				}
			}
			wasActive := burst.active
			line := burst.sample(now, s.TotalBytesUp.Load(), s.TotalBytesDown.Load())
			if burst.active && !wasActive {
				perStream.begin(now)
			}
			if line != "" {
				log.Print(line + perStream.end(now))
			}
		case now := <-ticker.C:
			active := reportedActive(s.ActiveConnections.Load())
			up := s.TotalBytesUp.Load()
			down := s.TotalBytesDown.Load()
			totalMB := float64(up+down) / (1024.0 * 1024.0)
			upMB := float64(up) / (1024.0 * 1024.0)
			downMB := float64(down) / (1024.0 * 1024.0)

			silence.check(now, active, up)
			journal.tick(now, up, down, 3*time.Second)
			if lowPowerMode.Load() && now.Sub(lastReport) < statsReportSleep {
				continue
			}
			lastReport = now

			// Пинг дописывается в конец строки: старые разборщики строки его не видят.
			if ms := ping.next(now); ms > 0 {
				log.Printf("[СТАТИСТИКА] Активных: %d | Трафик: %.2f МБ | ↓%.2f МБ / ↑%.2f МБ | Пинг: %d мс%s", active, totalMB, downMB, upMB, ms, s.streamsPart())
			} else {
				log.Printf("[СТАТИСТИКА] Активных: %d | Трафик: %.2f МБ | ↓%.2f МБ / ↑%.2f МБ%s", active, totalMB, downMB, upMB, s.streamsPart())
			}
		}
	}
}
