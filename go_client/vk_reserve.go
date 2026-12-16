package main

import (
	"context"
	"log"
	"sync/atomic"
	"time"
)

// Запас VK при выключенном экране (2.2.16). Журнал 15.12: пока трафик шёл напрямую до
// сервера, ещё 9 потоков через VK держали свои звонки и keepalive при выключенном экране —
// радио не засыпало, батарея 6 %/ч. Теперь, если экран выключен, белых списков нет и
// прямой путь работает дольше [vkReserveHold], через VK остаются [vkReserveKeep] потока
// первой группы, остальные засыпают и поднимаются, как только условие пропало.
const (
	vkReserveKeep = 2
	vkReserveHold = 60 * time.Second
)

var vkReserveSince atomic.Int64 // когда условие стало верным (UnixNano); 0 — неверно
var vkReserveLogged atomic.Bool

// vkReserveWanted — условие «спать лишним потокам VK» держится не меньше vkReserveHold.
func vkReserveWanted(useDirect bool, now time.Time) bool {
	if !lowPowerMode.Load() || whitelistMode.Load() || !useDirect {
		vkReserveSince.Store(0)
		if vkReserveLogged.Swap(false) {
			total := int(idleAllWorkers.Load())
			if idlePark.isParked() {
				total = int(idleKeepWorkers.Load())
			}
			health.setTotal(total)
			log.Printf("[ЭКОНОМИЯ] Бужу запасные потоки VK")
		}
		return false
	}
	n := now.UnixNano()
	vkReserveSince.CompareAndSwap(0, n)
	if now.Sub(time.Unix(0, vkReserveSince.Load())) < vkReserveHold {
		return false
	}
	if !vkReserveLogged.Swap(true) {
		health.setTotal(vkReserveKeep)
		log.Printf("[ЭКОНОМИЯ] Экран выключен, трафик идёт напрямую: через VK в запасе %d потока, остальные спят", vkReserveKeep)
	}
	return true
}

// vkReserveSleeps — этому потоку VK спать сейчас.
func vkReserveSleeps(d *Dispatcher, groupID, idx int) bool {
	if groupID == 1 && idx < vkReserveKeep {
		return false
	}
	_, _, useDirect := d.routeSnapshot()
	return vkReserveWanted(useDirect, time.Now())
}

// vkReserveWait ждёт, пока потоку можно работать; false — контекст завершён.
func vkReserveWait(ctx context.Context, d *Dispatcher, groupID, idx int) bool {
	for vkReserveSleeps(d, groupID, idx) {
		select {
		case <-time.After(3 * time.Second):
		case <-ctx.Done():
			return false
		}
	}
	return true
}

// vkReserveSession — контекст сессии, который закрывается, когда потоку пора спать.
// cut() — сессию закрыли ради экономии (это не ошибка потока).
func vkReserveSession(ctx context.Context, d *Dispatcher, groupID, idx int) (context.Context, context.CancelFunc, func() bool) {
	sctx, cancel := context.WithCancel(ctx)
	var cut atomic.Bool
	if groupID == 1 && idx < vkReserveKeep {
		return sctx, cancel, cut.Load
	}
	go func() {
		t := time.NewTicker(3 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-sctx.Done():
				return
			case <-t.C:
				if vkReserveSleeps(d, groupID, idx) {
					cut.Store(true)
					cancel()
					return
				}
			}
		}
	}()
	return sctx, cancel, cut.Load
}
