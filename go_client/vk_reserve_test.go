package main

import (
	"testing"
	"time"
)

func TestVkReserveNeedsScreenOffDirectAndHold(t *testing.T) {
	defer func() { lowPowerMode.Store(false); whitelistMode.Store(false); vkReserveSince.Store(0); vkReserveLogged.Store(false) }()
	now := time.Unix(1000, 0)
	lowPowerMode.Store(false)
	if vkReserveWanted(true, now) {
		t.Fatal("экран включён — не спать")
	}
	lowPowerMode.Store(true)
	if vkReserveWanted(true, now) {
		t.Fatal("сразу после выключения экрана — ещё не спать")
	}
	if !vkReserveWanted(true, now.Add(vkReserveHold)) {
		t.Fatal("через минуту прямого пути — спать")
	}
	if vkReserveWanted(false, now.Add(2*vkReserveHold)) {
		t.Fatal("прямой путь пропал — будить")
	}
	whitelistMode.Store(true)
	if vkReserveWanted(true, now.Add(5*vkReserveHold)) {
		t.Fatal("белые списки — не спать")
	}
}
