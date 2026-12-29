package main

import (
	"testing"
	"time"
)

func TestAppVersionLess(t *testing.T) {
	if !appVersionLess("2.2.9", "2.2.65") || appVersionLess("2.2.65", "2.2.65") || appVersionLess("2.3", "2.2.99") {
		t.Fatal("сравнение версий по числам")
	}
}

func TestStaleDevices(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	day := int64(24 * 3600)
	items := map[string]deviceInfo{
		"aaaaaaaa1": {Name: "A", App: "2.2.65", AppSince: now.Unix() - 2*day, LastSeen: now.Unix()},
		"bbbbbbbb1": {Name: "B", App: "2.2.62", AppSince: now.Unix() - 9*day, LastSeen: now.Unix() - 3600},
		"cccccccc1": {Name: "C", App: "2.2.60", LastSeen: now.Unix() - 10*day}, // давно не на связи
	}
	latest, stale := staleDevicesFrom(items, now)
	if latest != "2.2.65" || len(stale) != 1 || stale[0].name != "B" {
		t.Fatalf("latest=%s stale=%v", latest, stale)
	}
	// Новейшая версия появилась меньше суток назад — ещё рано отмечать.
	a := items["aaaaaaaa1"]
	a.AppSince = now.Unix() - 3600
	items["aaaaaaaa1"] = a
	if _, stale := staleDevicesFrom(items, now); len(stale) != 0 {
		t.Fatalf("рано: %v", stale)
	}
}
