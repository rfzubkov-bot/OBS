package main

import (
	"fmt"
	"time"
)

// Замер скорости по секундам (2.2.5): speedtest качает ~10 с, а строка
// [СТАТИСТИКА] в журнале — раз в 30 с, и пик в ней размывается. Здесь каждую
// секунду считается скорость; пока она выше порога — идёт «всплеск», а когда
// трафик стих на 3 с, в журнал пишется одна строка: время, длительность,
// пик и среднее по скачиванию и отдаче.
const (
	burstThresholdBps = 1_000_000 / 8 // 1 Мбит/с в любую сторону
	burstQuietSec     = 3
	burstMinSec       = 2 // короче — не пишем (фоновые всплески)
)

type speedBurst struct {
	lastUp, lastDown int64
	lastAt           time.Time
	active           bool
	start, end       time.Time
	quiet            int
	upBytes, dnBytes int64
	peakUp, peakDn   float64 // байт/с
	secs             int
}

// sample принимает счётчики раз в секунду; возвращает строку журнала, когда
// всплеск закончился.
func (b *speedBurst) sample(now time.Time, up, down int64) string {
	if b.lastAt.IsZero() || up < b.lastUp || down < b.lastDown {
		b.lastAt, b.lastUp, b.lastDown = now, up, down
		return ""
	}
	dt := now.Sub(b.lastAt).Seconds()
	if dt <= 0 {
		return ""
	}
	du, dd := up-b.lastUp, down-b.lastDown
	b.lastAt, b.lastUp, b.lastDown = now, up, down
	ru, rd := float64(du)/dt, float64(dd)/dt
	busy := ru >= burstThresholdBps || rd >= burstThresholdBps
	if !b.active {
		if !busy {
			return ""
		}
		*b = speedBurst{lastAt: b.lastAt, lastUp: b.lastUp, lastDown: b.lastDown, active: true, start: now.Add(-time.Duration(dt * float64(time.Second)))}
	}
	if busy {
		b.quiet = 0
		b.end = now
		b.secs++
		b.upBytes += du
		b.dnBytes += dd
		if ru > b.peakUp {
			b.peakUp = ru
		}
		if rd > b.peakDn {
			b.peakDn = rd
		}
		return ""
	}
	b.quiet++
	if b.quiet < burstQuietSec {
		return ""
	}
	return b.finish()
}

func (b *speedBurst) finish() string {
	b.active = false
	if b.secs < burstMinSec {
		return ""
	}
	dur := b.end.Sub(b.start).Seconds()
	mbit := func(bps float64) float64 { return bps * 8 / 1e6 }
	return fmt.Sprintf("[СКОРОСТЬ] %s–%s (%.0f с): ↓ пик %.1f / средн. %.1f Мбит/с · ↑ пик %.1f / средн. %.1f Мбит/с",
		b.start.Format("15:04:05"), b.end.Format("15:04:05"), dur,
		mbit(b.peakDn), mbit(float64(b.dnBytes)/dur), mbit(b.peakUp), mbit(float64(b.upBytes)/dur))
}
