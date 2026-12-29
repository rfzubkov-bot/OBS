package main

import (
	"sort"
	"strconv"
	"strings"
	"time"
)

// Отметка «не обновляется» в отчёте сервера (2.2.66): устройство на связи за последние
// трое суток, а версия OBS старше самой новой среди устройств сервера, которая появилась
// больше суток назад. Сутки — время на тихое обновление; дольше — телефон не обновляется
// (нет фоновой работы, не видит релиз, отказ в системном окне).

const (
	staleAppGrace  = 24 * time.Hour
	staleAppActive = 72 * time.Hour
)

// appVersionLess сравнивает версии вида 2.2.65 по числам; нечисловые части — как 0.
func appVersionLess(a, b string) bool {
	pa, pb := strings.Split(a, "."), strings.Split(b, ".")
	for i := 0; i < max(len(pa), len(pb)); i++ {
		var x, y int
		if i < len(pa) {
			x, _ = strconv.Atoi(strings.TrimSpace(pa[i]))
		}
		if i < len(pb) {
			y, _ = strconv.Atoi(strings.TrimSpace(pb[i]))
		}
		if x != y {
			return x < y
		}
	}
	return false
}

type staleDevice struct {
	name, app      string
	since, lastSee int64
}

// staleDevicesFrom — чистая часть для тестов: устройства, отставшие от новейшей версии.
func staleDevicesFrom(items map[string]deviceInfo, now time.Time) (latest string, out []staleDevice) {
	var latestSince int64
	for _, d := range items {
		if d.App == "" {
			continue
		}
		if latest == "" || appVersionLess(latest, d.App) {
			latest, latestSince = d.App, d.AppSince
		} else if d.App == latest && d.AppSince > 0 && (latestSince == 0 || d.AppSince < latestSince) {
			latestSince = d.AppSince
		}
	}
	if latest == "" || latestSince == 0 || now.Sub(time.Unix(latestSince, 0)) < staleAppGrace {
		return latest, nil
	}
	for id, d := range items {
		if d.App == "" || !appVersionLess(d.App, latest) || now.Sub(time.Unix(d.LastSeen, 0)) > staleAppActive {
			continue
		}
		name := d.Custom
		if name == "" {
			name = d.Name
		}
		if name == "" && len(id) >= 8 {
			name = id[:8]
		}
		out = append(out, staleDevice{name: name, app: d.App, since: d.AppSince, lastSee: d.LastSeen})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].name < out[j].name })
	return latest, out
}

func staleAppLines(now time.Time) []string {
	deviceInfos.Lock()
	items := make(map[string]deviceInfo, len(deviceInfos.items))
	for id, d := range deviceInfos.items {
		if d != nil {
			items[id] = *d
		}
	}
	deviceInfos.Unlock()
	latest, stale := staleDevicesFrom(items, now)
	lines := make([]string, 0, len(stale))
	for _, d := range stale {
		lines = append(lines, "«"+cleanDeviceText(d.name, 60)+"» · OBS "+d.app+" вместо "+latest+
			" · был на связи "+agoText(now.Sub(time.Unix(d.lastSee, 0)))+"\n")
	}
	return lines
}
