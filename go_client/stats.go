package main

import (
	"log"
	"sync/atomic"
	"time"
)

type Stats struct {
	TotalBytesUp      atomic.Int64
	TotalBytesDown    atomic.Int64
	ActiveConnections atomic.Int32
}

func NewStats() *Stats {
	return &Stats{}
}

func (s *Stats) RunLoop(shutdown <-chan struct{}) {
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	var ping pingReporter
	var silence wgSilenceWatch
	var journal workersJournal
	var burst speedBurst
	sec := time.NewTicker(time.Second)
	defer sec.Stop()

	for {
		select {
		case <-shutdown:
			return
		case now := <-sec.C:
			if line := burst.sample(now, s.TotalBytesUp.Load(), s.TotalBytesDown.Load()); line != "" {
				log.Print(line)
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

			// Пинг дописывается в конец строки: старые разборщики строки его не видят.
			if ms := ping.next(now); ms > 0 {
				log.Printf("[СТАТИСТИКА] Активных: %d | Трафик: %.2f МБ | ↓%.2f МБ / ↑%.2f МБ | Пинг: %d мс", active, totalMB, downMB, upMB, ms)
			} else {
				log.Printf("[СТАТИСТИКА] Активных: %d | Трафик: %.2f МБ | ↓%.2f МБ / ↑%.2f МБ", active, totalMB, downMB, upMB)
			}
		}
	}
}
