package main

// WARP: исходящий трафик выбранных клиентов уходит в интернет через Cloudflare
// WARP, остальных — напрямую с IP сервера.
//
// Устройство: userspace WireGuard-интерфейс wdttwarp (тот же wireguard-go, что
// и у основного туннеля), аккаунт WARP регистрируется через API Cloudflare
// (как это делает wgcf) и хранится в <config-dir>/warp.json. Маршрут по
// умолчанию через wdttwarp лежит в отдельной таблице warpTable; для каждого
// адреса устройства клиента с включённым WARP (10.66.x.x и 10.70.x.x)
// добавляется правило «from <адрес> lookup warpTable». Трафик самого сервера
// (в том числе UDP до серверов WARP) идёт по основной таблице.

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/curve25519"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun"
)

// Имена меняет applyInstance (instance.go).
var (
	warpIfaceName = "wdttwarp"
	warpTable     = "2408"
	warpRulePref  = "2408"
	warpSelfPref  = "2407"
)

const (
	warpMTU       = 1280
	warpAPI       = "https://api.cloudflareclient.com/v0a2158"
	// Публичный ключ серверов WARP одинаков для всех аккаунтов.
	warpDefaultPeerKey  = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
	warpDefaultEndpoint = "162.159.192.1:2408"
)

type warpConfig struct {
	Enabled       bool   `json:"enabled"`
	PrivateKey    string `json:"private_key"`
	AddressV4     string `json:"address_v4"`
	PeerPublicKey string `json:"peer_public_key"`
	Endpoint      string `json:"endpoint"`
	AccountID     string `json:"account_id"`
	Token         string `json:"token"`
}

type warpState struct {
	mu        sync.Mutex
	configDir string
	cfg       warpConfig
	dev       *device.Device
	running   bool
	lastErr   string
	applied   map[string]struct{}
	startedAt time.Time
}

var warp = &warpState{applied: map[string]struct{}{}}

func (w *warpState) path() string { return filepath.Join(w.configDir, "warp.json") }

func (w *warpState) load() {
	data, err := os.ReadFile(w.path())
	if err != nil {
		return
	}
	_ = json.Unmarshal(data, &w.cfg)
}

func (w *warpState) save() error {
	data, err := json.MarshalIndent(w.cfg, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(w.path(), data, 0600)
}

// warpRegister создаёт бесплатный аккаунт WARP и записывает ключи в w.cfg.
func (w *warpState) register() error {
	var priv [32]byte
	if _, err := rand.Read(priv[:]); err != nil {
		return err
	}
	priv[0] &= 248
	priv[31] = (priv[31] & 127) | 64
	pub, err := curve25519.X25519(priv[:], curve25519.Basepoint)
	if err != nil {
		return err
	}
	body, _ := json.Marshal(map[string]interface{}{
		"install_id":   "",
		"fcm_token":    "",
		"tos":          time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
		"key":          base64.StdEncoding.EncodeToString(pub),
		"type":         "Android",
		"model":        "PC",
		"locale":       "en_US",
		"warp_enabled": true,
	})
	resp, err := warpRequest("POST", warpAPI+"/reg", "", body)
	if err != nil {
		return fmt.Errorf("регистрация WARP: %w", err)
	}
	var reg struct {
		ID     string `json:"id"`
		Token  string `json:"token"`
		Config struct {
			Peers []struct {
				PublicKey string `json:"public_key"`
				Endpoint  struct {
					V4   string `json:"v4"`
					Host string `json:"host"`
				} `json:"endpoint"`
			} `json:"peers"`
			Interface struct {
				Addresses struct {
					V4 string `json:"v4"`
				} `json:"addresses"`
			} `json:"interface"`
		} `json:"config"`
	}
	if err := json.Unmarshal(resp, &reg); err != nil {
		return fmt.Errorf("ответ WARP: %w", err)
	}
	if reg.ID == "" || reg.Config.Interface.Addresses.V4 == "" {
		return errors.New("WARP не выдал адрес")
	}
	// На части аккаунтов WARP включается отдельным запросом.
	_, _ = warpRequest("PATCH", warpAPI+"/reg/"+reg.ID, reg.Token, []byte(`{"warp_enabled":true}`))

	w.cfg.PrivateKey = base64.StdEncoding.EncodeToString(priv[:])
	w.cfg.AddressV4 = reg.Config.Interface.Addresses.V4
	w.cfg.AccountID = reg.ID
	w.cfg.Token = reg.Token
	w.cfg.PeerPublicKey = warpDefaultPeerKey
	w.cfg.Endpoint = warpDefaultEndpoint
	if len(reg.Config.Peers) > 0 {
		p := reg.Config.Peers[0]
		if p.PublicKey != "" {
			w.cfg.PeerPublicKey = p.PublicKey
		}
		if host, _, err := net.SplitHostPort(p.Endpoint.V4); err == nil && host != "" {
			w.cfg.Endpoint = net.JoinHostPort(host, "2408")
		}
	}
	return nil
}

func warpRequest(method, url, token string, body []byte) ([]byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, url, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json; charset=UTF-8")
	req.Header.Set("User-Agent", "okhttp/3.12.1")
	req.Header.Set("CF-Client-Version", "a-6.30-2158")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode/100 != 2 {
		return data, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	return data, nil
}

func ipQuiet(args ...string) error {
	out, err := exec.Command("ip", args...).CombinedOutput()
	if err != nil {
		return fmt.Errorf("ip %s: %v %s", strings.Join(args, " "), err, strings.TrimSpace(string(out)))
	}
	return nil
}

func writeSysctl(path, value string) { _ = os.WriteFile(path, []byte(value), 0644) }

// start поднимает интерфейс WARP. Вызывающий держит w.mu.
func (w *warpState) start() error {
	if w.running {
		return nil
	}
	if w.cfg.PrivateKey == "" {
		if err := w.register(); err != nil {
			return err
		}
		if err := w.save(); err != nil {
			return err
		}
	}
	privHex, err := b64ToHex(w.cfg.PrivateKey)
	if err != nil {
		return err
	}
	peerHex, err := b64ToHex(w.cfg.PeerPublicKey)
	if err != nil {
		return err
	}
	endpoint := w.cfg.Endpoint
	if endpoint == "" {
		endpoint = warpDefaultEndpoint
	}

	runCmdSilent("ip", "link", "del", warpIfaceName)
	tunDev, err := tun.CreateTUN(warpIfaceName, warpMTU)
	if err != nil {
		return fmt.Errorf("интерфейс WARP: %w", err)
	}
	dev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[WARP] "))
	ipc := fmt.Sprintf("private_key=%s\npublic_key=%s\nendpoint=%s\nallowed_ip=0.0.0.0/0\npersistent_keepalive_interval=25\n",
		privHex, peerHex, endpoint)
	if err := dev.IpcSet(ipc); err != nil {
		dev.Close()
		return fmt.Errorf("настройка WARP: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return err
	}
	addr := w.cfg.AddressV4
	if !strings.Contains(addr, "/") {
		addr += "/32"
	}
	steps := [][]string{
		{"addr", "replace", addr, "dev", warpIfaceName},
		{"link", "set", warpIfaceName, "up", "mtu", strconv.Itoa(warpMTU)},
		{"route", "replace", "default", "dev", warpIfaceName, "table", warpTable},
	}
	for _, s := range steps {
		if err := ipQuiet(s...); err != nil {
			dev.Close()
			runCmdSilent("ip", "link", "del", warpIfaceName)
			return err
		}
	}
	// Ответы из WARP приходят на интерфейс, через который сервер не ведёт
	// обратный маршрут к их источнику: строгий rp_filter их бы отбросил.
	// Своё правило для адреса WARP: им пользуется проверка «Проверить WARP».
	runCmdSilent("ip", "rule", "del", "pref", warpSelfPref)
	_ = ipQuiet("rule", "add", "from", strings.Split(w.cfg.AddressV4, "/")[0]+"/32", "lookup", warpTable, "pref", warpSelfPref)
	writeSysctl("/proc/sys/net/ipv4/conf/all/rp_filter", "2")
	writeSysctl("/proc/sys/net/ipv4/conf/"+warpIfaceName+"/rp_filter", "2")
	warpNAT(true)

	w.dev = dev
	w.running = true
	w.startedAt = time.Now()
	w.applied = map[string]struct{}{}
	log.Printf("[WARP] Запущен: %s через %s", w.cfg.AddressV4, endpoint)
	return nil
}

// stop снимает правила и интерфейс. Вызывающий держит w.mu.
func (w *warpState) stop() {
	warpFlushRules()
	runCmdSilent("ip", "rule", "del", "pref", warpSelfPref)
	warpNAT(false)
	runCmdSilent("ip", "route", "flush", "table", warpTable)
	if w.dev != nil {
		w.dev.Close()
		w.dev = nil
	}
	runCmdSilent("ip", "link", "del", warpIfaceName)
	w.running = false
	w.applied = map[string]struct{}{}
}

func warpNAT(add bool) {
	for _, cidr := range []string{subnetWG + ".0.0/16", subnetRaw + ".0.0/16"} {
		switch {
		case commandExists("iptables"):
			for i := 0; i < 3; i++ {
				exec.Command("iptables", "-t", "nat", "-D", "POSTROUTING", "-s", cidr, "-o", warpIfaceName, "-m", "comment", "--comment", iptComment, "-j", "MASQUERADE").Run()
			}
			if add {
				exec.Command("iptables", "-t", "nat", "-I", "POSTROUTING", "1", "-s", cidr, "-o", warpIfaceName, "-m", "comment", "--comment", iptComment, "-j", "MASQUERADE").Run()
			}
		case commandExists("nft"):
			if add {
				exec.Command("nft", "add", "table", "ip", nftPrefix+"warp").Run()
				exec.Command("nft", "add", "chain", "ip", nftPrefix+"warp", "postrouting", "{ type nat hook postrouting priority 100; }").Run()
				exec.Command("nft", "add", "rule", "ip", nftPrefix+"warp", "postrouting", "ip", "saddr", cidr, "oifname", warpIfaceName, "masquerade").Run()
			} else {
				exec.Command("nft", "delete", "table", "ip", nftPrefix+"warp").Run()
			}
		}
	}
	if commandExists("iptables") {
		for _, dir := range []string{"-i", "-o"} {
			exec.Command("iptables", "-D", "FORWARD", dir, warpIfaceName, "-m", "comment", "--comment", iptComment, "-j", "ACCEPT").Run()
			if add {
				exec.Command("iptables", "-I", "FORWARD", dir, warpIfaceName, "-m", "comment", "--comment", iptComment, "-j", "ACCEPT").Run()
			}
		}
		if add && activeSplit.Load() != nil {
			rejectQUIC() // остаётся выше ACCEPT для WARP
		}
	}
}

func warpFlushRules() {
	for i := 0; i < 2000; i++ {
		if exec.Command("ip", "rule", "del", "pref", warpRulePref).Run() != nil {
			return
		}
	}
}

// warpWantedIPsLocked — адреса устройств клиентов с включённым WARP. Вызывающий держит dbMutex.
func warpWantedIPsLocked() map[string]struct{} {
	out := map[string]struct{}{}
	now := time.Now().Unix()
	for _, entry := range db.Passwords {
		if entry == nil || !entry.Warp || entry.IsDeactivated || (entry.ExpiresAt > 0 && entry.ExpiresAt <= now) {
			continue
		}
		ids := entry.DeviceIDs
		if len(ids) == 0 && entry.DeviceID != "" {
			ids = []string{entry.DeviceID}
		}
		for _, id := range ids {
			dev := db.Devices[id]
			if dev == nil {
				continue
			}
			for _, ip := range []string{dev.IP, dev.RawIP} {
				if ip = strings.TrimSpace(strings.Split(ip, "/")[0]); net.ParseIP(ip) != nil {
					out[ip] = struct{}{}
				}
			}
		}
	}
	return out
}

// syncWarpRules приводит правила маршрутизации к списку клиентов с WARP.
func syncWarpRules() {
	dbMutex.Lock()
	wanted := warpWantedIPsLocked()
	dbMutex.Unlock()

	warp.mu.Lock()
	defer warp.mu.Unlock()
	if !warp.running {
		return
	}
	if warpBypassed {
		wanted = map[string]struct{}{} // WARP is down: everyone directly (warp_health.go)
	}
	for ip := range warp.applied {
		if _, ok := wanted[ip]; !ok {
			if ipQuiet("rule", "del", "from", ip+"/32", "lookup", warpTable, "pref", warpRulePref) == nil {
				delete(warp.applied, ip)
			}
		}
	}
	for ip := range wanted {
		if _, ok := warp.applied[ip]; ok {
			continue
		}
		if err := ipQuiet("rule", "add", "from", ip+"/32", "lookup", warpTable, "pref", warpRulePref); err == nil {
			warp.applied[ip] = struct{}{}
		} else {
			warp.lastErr = err.Error()
		}
	}
}

// startWarp вызывается при старте сервера: поднимает WARP, если он был включён.
func startWarp(ctx context.Context, configDir string) {
	warp.mu.Lock()
	warp.configDir = configDir
	warp.load()
	warpFlushRules()
	warpCleanupForeignRules()
	if warp.cfg.Enabled {
		if err := warp.start(); err != nil {
			warp.lastErr = err.Error()
			log.Printf("[WARP] Не запущен: %v", err)
		}
	}
	warp.mu.Unlock()

	go func() {
		ticker := time.NewTicker(5 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				warp.mu.Lock()
				warp.stop()
				warp.mu.Unlock()
				return
			case <-ticker.C:
				syncWarpRules()
			}
		}
	}()
	go warpHealthLoop(ctx)
}

func setWarpEnabled(enabled bool) error {
	warp.mu.Lock()
	var err error
	if enabled {
		err = warp.start()
		if err == nil {
			warp.lastErr = ""
		}
	} else {
		warp.stop()
	}
	if err == nil {
		warp.cfg.Enabled = enabled
		err = warp.save()
	} else {
		warp.lastErr = err.Error()
	}
	warp.mu.Unlock()
	if err == nil {
		syncWarpRules()
	}
	return err
}

func warpStatus() map[string]interface{} {
	dbMutex.Lock()
	clients := 0
	for _, e := range db.Passwords {
		if e != nil && e.Warp {
			clients++
		}
	}
	dbMutex.Unlock()

	warp.mu.Lock()
	defer warp.mu.Unlock()
	st := map[string]interface{}{
		"enabled":      warp.cfg.Enabled,
		"running":      warp.running,
		"address":      warp.cfg.AddressV4,
		"endpoint":     warp.cfg.Endpoint,
		"registered":   warp.cfg.PrivateKey != "",
		"error":        warp.lastErr,
		"clients":      clients,
		"routed_ips":   len(warp.applied),
		"bypassed":     warpBypassed,
		"handshake_ok": false,
	}
	if warp.dev != nil {
		var buf bytes.Buffer
		if err := warp.dev.IpcGetOperation(&buf); err == nil {
			for _, line := range strings.Split(buf.String(), "\n") {
				if strings.HasPrefix(line, "last_handshake_time_sec=") {
					sec, _ := strconv.ParseInt(strings.TrimPrefix(line, "last_handshake_time_sec="), 10, 64)
					st["last_handshake"] = sec
					st["handshake_ok"] = sec > 0 && time.Since(time.Unix(sec, 0)) < 3*time.Minute
				}
			}
		}
	}
	return st
}

// warpAppliedList — для отладки: какие адреса сейчас идут через WARP.
func warpAppliedList() []string {
	warp.mu.Lock()
	defer warp.mu.Unlock()
	out := make([]string, 0, len(warp.applied))
	for ip := range warp.applied {
		out = append(out, ip)
	}
	sort.Strings(out)
	return out
}

var _ = hex.EncodeToString

// warpSelfTest — запрос к Cloudflare с адреса WARP: работает ли туннель и какой IP на выходе.
func warpSelfTest() map[string]interface{} {
	out := map[string]interface{}{"ok": false}
	warp.mu.Lock()
	running := warp.running
	addr := strings.Split(warp.cfg.AddressV4, "/")[0]
	warp.mu.Unlock()
	if !running {
		out["error"] = "WARP на сервере не запущен"
		return out
	}
	local, err := net.ResolveTCPAddr("tcp", net.JoinHostPort(addr, "0"))
	if err != nil {
		out["error"] = err.Error()
		return out
	}
	client := &http.Client{
		Timeout: 10 * time.Second,
		Transport: &http.Transport{
			DialContext: (&net.Dialer{LocalAddr: local, Timeout: 8 * time.Second}).DialContext,
		},
	}
	resp, err := client.Get("http://1.1.1.1/cdn-cgi/trace")
	if err != nil {
		out["error"] = "нет ответа через WARP: " + err.Error()
		return out
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	for _, line := range strings.Split(string(body), "\n") {
		if k, v, ok := strings.Cut(strings.TrimSpace(line), "="); ok {
			switch k {
			case "ip":
				out["ip"] = v
			case "warp":
				out["warp"] = v
			case "colo":
				out["colo"] = v
			case "loc":
				out["loc"] = v
			}
		}
	}
	out["ok"] = out["warp"] == "on" || out["warp"] == "plus"
	if out["ok"] != true && out["error"] == nil {
		out["error"] = "Cloudflare не видит WARP (warp=" + fmt.Sprint(out["warp"]) + ")"
	}
	return out
}

// warpWantedList — адреса клиентов, которым нужен WARP (для проверки).
func warpWantedList() []string {
	dbMutex.Lock()
	wanted := warpWantedIPsLocked()
	dbMutex.Unlock()
	out := make([]string, 0, len(wanted))
	for ip := range wanted {
		out = append(out, ip)
	}
	sort.Strings(out)
	return out
}
