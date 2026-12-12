package main

// WARP health: a WARP that stopped passing traffic (lost handshake, blocked
// endpoint) used to keep every WARP client routed into it — the clients had
// pings (answered by the server) and no internet. Now the server checks WARP
// with a real request every warpCheckEvery; after warpFailsToBypass failures in
// a row it takes the clients' rules down (they go out directly from the server
// IP) and restarts the WARP interface now and then; when WARP answers again the
// rules come back.

import (
	"context"
	"log"
	"os/exec"
	"strings"
	"time"
)

const (
	// 2.2.10: было 30 с — сломанный WARP держал трафик клиентов до 1,5 мин
	// (журнал 12.12, 06:26–06:27 UTC). Теперь обход — за 20–30 с.
	warpCheckEvery    = 10 * time.Second
	warpFailsToBypass = 2
	warpRestartEvery  = 5 * time.Minute
)

// warpBypassed: WARP is down, clients go out directly. Guarded by warp.mu.
var warpBypassed bool

func warpHealthLoop(ctx context.Context) {
	fails := 0
	var lastRestart time.Time
	t := time.NewTicker(warpCheckEvery)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		warp.mu.Lock()
		running := warp.running
		warp.mu.Unlock()
		if !running || len(warpWantedList()) == 0 {
			fails = 0
			continue
		}
		r := warpSelfTest()
		if r["ok"] == true {
			fails = 0
			warp.mu.Lock()
			was := warpBypassed
			warpBypassed = false
			warp.mu.Unlock()
			if was {
				log.Printf("[WARP] Снова работает — клиенты с WARP опять идут через него")
				syncWarpRules()
			}
			continue
		}
		fails++
		if fails < warpFailsToBypass {
			continue
		}
		warp.mu.Lock()
		if !warpBypassed {
			warpBypassed = true
			warp.lastErr = "WARP не отвечает — клиенты временно идут напрямую"
			log.Printf("[WARP] Не работает (%v) — клиенты временно идут напрямую с IP сервера", r["error"])
		}
		// Try to bring the tunnel back (a fresh handshake, maybe another endpoint).
		if time.Since(lastRestart) > warpRestartEvery {
			lastRestart = time.Now()
			warp.stop()
			if err := warp.start(); err != nil {
				warp.lastErr = err.Error()
				log.Printf("[WARP] Перезапуск не удался: %v", err)
			} else {
				log.Printf("[WARP] Интерфейс перезапущен")
			}
		}
		warp.mu.Unlock()
		syncWarpRules()
	}
}

// warpCleanupForeignRules removes "from <our client address> lookup <other table>"
// rules left by older server versions (another table/pref than ours). Rules of
// another WDTT install on the same server use other subnets and stay untouched.
func warpCleanupForeignRules() {
	out, err := exec.Command("ip", "rule", "show").Output()
	if err != nil {
		return
	}
	ours := []string{subnetWG + ".", subnetRaw + "."}
	removed := 0
	for _, line := range strings.Split(string(out), "\n") {
		pref, rest, ok := strings.Cut(strings.TrimSpace(line), ":")
		if !ok {
			continue
		}
		f := strings.Fields(rest)
		// from <addr> lookup <table>
		if len(f) != 4 || f[0] != "from" || f[2] != "lookup" {
			continue
		}
		addr := strings.Split(f[1], "/")[0]
		mine := false
		for _, p := range ours {
			if strings.HasPrefix(addr, p) {
				mine = true
			}
		}
		if !mine || (strings.TrimSpace(pref) == warpRulePref && f[3] == warpTable) {
			continue
		}
		if exec.Command("ip", "rule", "del", "pref", strings.TrimSpace(pref), "from", f[1], "lookup", f[3]).Run() == nil {
			removed++
		}
	}
	if removed > 0 {
		log.Printf("[WARP] Удалены старые правила маршрутизации: %d", removed)
	}
}
