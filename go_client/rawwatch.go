// SPDX-License-Identifier: MIT
// rawwatch.go — RAW mode without a VPN interface is not "connected".

package main

import (
	"context"
	"log"
	"sync/atomic"
	"time"
)

var (
	rawModeActive  atomic.Bool
	rawTunAttached atomic.Bool
	// rawConfUnanswered: поток поднялся, запрос настроек ушёл rawConfTries раз,
	// а сервер молчит. Без этого 50 с без настроек — просто нет связи.
	rawConfUnanswered atomic.Bool
)

// rawNoConfigAfter: no RAW config by then — the server most likely has no RAW
// listener (an original WDTT install, or the port is closed). The app reads the
// marker line and switches the profile to WireGuard.
const (
	rawNoConfigAfter  = 50 * time.Second
	rawNoConfigMarker = "[RAW] Сервер не выдал настройки RAW"
)

// rawFreezeGap: пауза между тиками длиннее этой — телефон заморозил процесс
// (vivo делает так при выключенном экране), это время не считается. Журнал
// 10.12 18:18: экран погас сразу после запуска, процесс простоял 4 мин, и по
// пробуждении «50 с без настроек» перевели профиль на WireGuard на сутки.
const rawFreezeGap = 3 * time.Second

func watchRawConfig(ctx context.Context) {
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	if !serverHasNoRaw(ctx, tick.C, time.Now) {
		return
	}
	log.Printf("%s за %d с — RAW на сервере, похоже, не включён или порт закрыт", rawNoConfigMarker, int(rawNoConfigAfter.Seconds()))
}

// serverHasNoRaw ждёт rawNoConfigAfter, а потом — пока сервер не оставит запрос
// настроек без ответа. false — настройки пришли или ctx отменён.
func serverHasNoRaw(ctx context.Context, tick <-chan time.Time, now func() time.Time) bool {
	for need := rawNoConfigAfter; waitAwake(ctx, tick, need, rawFreezeGap, now); need = time.Second {
		if rawTunAttached.Load() {
			return false
		}
		if rawConfUnanswered.Load() {
			return true
		}
	}
	return false
}

// reportedActive: in RAW mode streams do not count until the VPN interface is up.
func reportedActive(active int32) int32 {
	if rawModeActive.Load() && !rawTunAttached.Load() {
		return 0
	}
	return active
}

// waitAwake ждёт, пока процесс реально проработает need (паузы длиннее gap не
// считаются). false — ctx отменён.
func waitAwake(ctx context.Context, tick <-chan time.Time, need, gap time.Duration, now func() time.Time) bool {
	var awake time.Duration
	last := now()
	for awake < need {
		select {
		case <-ctx.Done():
			return false
		case <-tick:
		}
		t := now()
		if d := t.Sub(last); d <= gap {
			awake += d
		}
		last = t
	}
	return true
}
