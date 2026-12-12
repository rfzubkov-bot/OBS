// SPDX-License-Identifier: MIT
// wgconf_refresh.go — the WireGuard config can change while the client runs.
//
// The config is normally fetched once, by the first worker. When the server is
// reinstalled it gets a new WireGuard key: the workers reconnect (keepalive and
// ping look fine), but the phone keeps the old server key and WireGuard
// handshakes go unanswered — "connected" with no internet. So a reconnecting
// worker asks for the config again (GETCONF also authenticates, like AUTH),
// at most once per wgRecheckEvery; a different config is printed again and the
// app restarts the VPN interface with it.

package main

import (
	"fmt"
	"log"
	"os"
	"strings"
	"sync"
	"time"
)

const wgRecheckEvery = 20 * time.Second

var (
	wgConfMu      sync.Mutex
	wgConfLast    string // config as delivered (before MTU is added)
	wgConfCheckAt time.Time
	wgConfRefresh bool // vpn mode: the app re-applies a printed config
)

// noteWgConfigDelivered remembers the config the first worker delivered.
func noteWgConfigDelivered(conf string) {
	wgConfMu.Lock()
	wgConfLast = strings.TrimSpace(conf)
	wgConfCheckAt = time.Now()
	wgConfMu.Unlock()
}

// shouldRecheckWgConfig: this (re)connecting worker should ask for the config
// instead of a plain AUTH. True at most once per wgRecheckEvery.
func shouldRecheckWgConfig(now time.Time) bool {
	wgConfMu.Lock()
	defer wgConfMu.Unlock()
	if !wgConfRefresh || wgConfLast == "" || now.Sub(wgConfCheckAt) < wgRecheckEvery {
		return false
	}
	wgConfCheckAt = now
	return true
}

// wgConfigChanged records [conf] and reports whether it differs from the last one.
func wgConfigChanged(conf string) bool {
	conf = strings.TrimSpace(conf)
	if conf == "" {
		return false
	}
	wgConfMu.Lock()
	defer wgConfMu.Unlock()
	if conf == wgConfLast {
		return false
	}
	wgConfLast = conf
	return true
}

// refreshWgConfigFrom handles a config fetched by a reconnecting worker.
func refreshWgConfigFrom(sessionID int, conf string) {
	if !wgConfigChanged(conf) {
		return
	}
	log.Printf("[КОНФИГ] Сервер выдал новый WireGuard-конфиг (воркер #%d): сервер переустановлен или сменил ключ — обновляю VPN", sessionID)
	announceWgConfig(conf)
}

// announceWgConfig prints the config box the app reads (and starts the VPN
// interface from), saves wg-turn.conf and returns the config with MTU.
func announceWgConfig(rawConf string) string {
	finalConf := rawConf
	if !strings.Contains(finalConf, "MTU =") {
		var newLines []string
		for _, line := range strings.Split(finalConf, "\n") {
			newLines = append(newLines, line)
			if strings.TrimSpace(line) == "[Interface]" {
				newLines = append(newLines, "MTU = 1280")
			}
		}
		finalConf = strings.Join(newLines, "\n")
	}
	// One write: worker logs share the pipe, and a log line inside the box would
	// end up in the config the app reads.
	var box strings.Builder
	box.WriteString("\n╔══════════════ WireGuard Конфиг ══════════════╗\n")
	for _, line := range strings.Split(finalConf, "\n") {
		fmt.Fprintf(&box, "║ %-44s ║\n", line)
	}
	box.WriteString("╚══════════════════════════════════════════════╝\n")
	os.Stdout.WriteString(box.String())
	if err := os.WriteFile("wg-turn.conf", []byte(finalConf+"\n"), 0600); err != nil {
		log.Printf("[КОНФИГ] Ошибка сохранения: %v", err)
	} else {
		log.Println("[КОНФИГ] Сохранён в wg-turn.conf")
	}
	return finalConf
}


// Silent local WireGuard. With PersistentKeepalive = 25 the phone's WireGuard
// sends something at least every 25 s. If the workers are up but nothing comes
// from it for wgSilenceAfter, its interface is stuck — seen after a switch from
// mobile data to Wi-Fi: transport reconnected, WireGuard sent nothing. The app
// restarts the VPN interface on this line (TunnelManager, WG_SILENT_MARKER).
const (
	wgSilenceAfter  = 45 * time.Second
	wgSilenceRepeat = 90 * time.Second
	wgSilentMarker  = "[WG] Локальный WireGuard молчит"
)

type wgSilenceWatch struct {
	lastUp       int64
	lastUpAt     time.Time
	lastWarnedAt time.Time
}

func (w *wgSilenceWatch) check(now time.Time, active int32, up int64) {
	wgConfMu.Lock()
	watching := wgConfRefresh && wgConfLast != ""
	wgConfMu.Unlock()
	if !watching || active <= 0 {
		w.lastUpAt = now
		w.lastUp = up
		return
	}
	if up != w.lastUp || w.lastUpAt.IsZero() {
		w.lastUp = up
		w.lastUpAt = now
		return
	}
	silent := now.Sub(w.lastUpAt)
	limit := wgSilenceAfter
	if lowPowerMode.Load() {
		// Screen off: Doze may hold WireGuard's timers; do not flap the VPN.
		limit = 3 * wgSilenceAfter
	}
	if silent < limit || now.Sub(w.lastWarnedAt) < wgSilenceRepeat {
		return
	}
	w.lastWarnedAt = now
	log.Printf("%s %d с при живых потоках (%d) — перезапускаю VPN-интерфейс", wgSilentMarker, int(silent.Seconds()), active)
}
