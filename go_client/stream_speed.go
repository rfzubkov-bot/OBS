package main

import (
	"fmt"
	"sort"
	"time"
)

// 2.2.64: к строке [СКОРОСТЬ] — скорость на один поток и сброс очереди
// (lossy_pipe.go). По Хабру VK режет relay TURN до ~250 кбит/с на соединение:
// по средней скорости на поток видно, когда зажмёт сильнее.
var perStream streamSpeed

type streamSpeed struct {
	at    time.Time
	rx    map[*sessionLiveness]int64
	drops int64
}

func streamRxSnapshot() map[*sessionLiveness]int64 {
	d := activeDispatcher.Load()
	if d == nil {
		return nil
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	out := make(map[*sessionLiveness]int64, len(d.workers))
	for _, w := range d.workers {
		if w.Live != nil && !w.Slow.Load() && !w.Standby.Load() {
			out[w.Live] = w.Live.rxBytes.Load()
		}
	}
	return out
}

func (s *streamSpeed) begin(now time.Time) {
	s.at, s.rx, s.drops = now, streamRxSnapshot(), lossyPipeDrops.Load()
}

func (s *streamSpeed) end(now time.Time) string {
	if s.at.IsZero() {
		return ""
	}
	return formatStreamSpeed(now.Sub(s.at), s.rx, streamRxSnapshot(), lossyPipeDrops.Load()-s.drops)
}

// formatStreamSpeed — « · на поток ↓ средн. 310 / макс 620 кбит/с (12 потоков)».
// Считаются только потоки, по которым за всплеск что-то пришло.
func formatStreamSpeed(dur time.Duration, before, after map[*sessionLiveness]int64, drops int64) string {
	sec := dur.Seconds()
	var rates []float64
	if sec > 0 {
		for l, b := range before {
			if a, ok := after[l]; ok && a > b {
				rates = append(rates, float64(a-b)*8/1000/sec)
			}
		}
	}
	out := ""
	if len(rates) > 0 {
		sort.Float64s(rates)
		sum := 0.0
		for _, r := range rates {
			sum += r
		}
		out = fmt.Sprintf(" · на поток ↓ средн. %.0f / макс %.0f кбит/с (%d потоков)", sum/float64(len(rates)), rates[len(rates)-1], len(rates))
	}
	if drops > 0 {
		out += fmt.Sprintf(" · очередь relay переполнялась: сброшено %d пакетов", drops)
	}
	return out
}
