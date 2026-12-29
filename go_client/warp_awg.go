package main

// Профиль WARP (2.2.60, план п. 48): Cloudflare WARP через AmneziaWG 1.5, без сервера OBS.
//
// Телефон сам регистрирует аккаунт и хранит его в профиле ссылкой
// warp://<приватный ключ>@<адрес>:<порт>?pub=<ключ Cloudflare>&ip=<адрес в туннеле>.
// На стороне Cloudflare обычный WireGuard, поэтому маскировка — только то, что он
// отбрасывает: мусорные пакеты (jc) и пакет, похожий на начало QUIC (i1). Менять
// заголовки и размеры (h1–h4, s1–s4) нельзя: WARP не ответит.

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"log"
	"net/netip"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
)

const (
	warpScheme = "warp://"
	warpMTU    = 1280
	warpDNS    = "1.1.1.1,1.0.0.1"
	// Столько ждём рукопожатия на одном адресе, прежде чем взять следующий.
	warpEndpointWait = 6 * time.Second
	warpPingEvery    = 15 * time.Second
	warpPingSleep    = 2 * time.Minute
	// Столько проверок подряд (раз в 3 с) без ответа и данных — связи нет.
	warpMisses = 4
	// QUIC v1 Initial на 1200 байт: заголовок, случайный DCID, длина 1182 и случайные данные.
	warpMaskQUIC = "<b 0xc00000000108><r 8><b 0x0000449e><r 1182>"
)

// warpPorts — порты, на которых WARP принимает WireGuard.
var warpPorts = []uint16{2408, 500, 1701, 4500}

// warpHosts — запасные адреса WARP на случай, если выданный закрыт.
var warpHosts = []string{"162.159.192.1", "162.159.195.1", "188.114.97.1"}

type warpConf struct {
	privHex, pubHex string
	ip              netip.Addr
	endpoint        netip.AddrPort
}

func isWarpLink(link string) bool {
	return strings.HasPrefix(strings.ToLower(strings.TrimSpace(link)), warpScheme)
}

func warpKeyHex(s string) (string, error) {
	b, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(s, "="))
	if err != nil || len(b) != 32 {
		return "", errors.New("неверный ключ WARP")
	}
	return hex.EncodeToString(b), nil
}

func parseWarpLink(link string) (warpConf, error) {
	var c warpConf
	u, err := url.Parse(strings.TrimSpace(link))
	if err != nil || u.Scheme != "warp" || u.User == nil {
		return c, errors.New("неверная ссылка WARP") // без текста ссылки: в ней ключ
	}
	if c.privHex, err = warpKeyHex(u.User.Username()); err != nil {
		return c, err
	}
	if c.pubHex, err = warpKeyHex(u.Query().Get("pub")); err != nil {
		return c, err
	}
	if c.ip, err = netip.ParseAddr(u.Query().Get("ip")); err != nil || !c.ip.Is4() {
		return c, errors.New("неверный адрес в туннеле WARP")
	}
	if c.endpoint, err = netip.ParseAddrPort(u.Host); err != nil {
		return c, errors.New("неверный адрес сервера WARP")
	}
	return c, nil
}

// endpoints — выданный адрес на всех портах, затем запасные адреса.
func (c warpConf) endpoints() []netip.AddrPort {
	out := []netip.AddrPort{c.endpoint}
	seen := map[netip.AddrPort]bool{c.endpoint: true}
	hosts := []netip.Addr{c.endpoint.Addr()}
	for _, h := range warpHosts {
		hosts = append(hosts, netip.MustParseAddr(h))
	}
	for _, h := range hosts {
		for _, p := range warpPorts {
			if ap := netip.AddrPortFrom(h, p); !seen[ap] {
				seen[ap] = true
				out = append(out, ap)
			}
		}
	}
	return out
}

func (c warpConf) uapi() string {
	return fmt.Sprintf("private_key=%s\njc=4\njmin=40\njmax=70\ni1=%s\nreplace_peers=true\npublic_key=%s\n"+
		"endpoint=%s\npersistent_keepalive_interval=25\nallowed_ip=0.0.0.0/0\n",
		c.privHex, warpMaskQUIC, c.pubHex, c.endpoint)
}

type warpStats struct{ rx, tx int64 }

func warpDeviceStats(dev *device.Device) warpStats {
	var b bytes.Buffer
	if dev.IpcGetOperation(&b) != nil {
		return warpStats{}
	}
	return parseWarpStats(b.String())
}

func parseWarpStats(s string) warpStats {
	var st warpStats
	for _, line := range strings.Split(s, "\n") {
		k, v, _ := strings.Cut(line, "=")
		n, _ := strconv.ParseInt(v, 10, 64)
		switch k {
		case "rx_bytes":
			st.rx = n
		case "tx_bytes":
			st.tx = n
		}
	}
	return st
}

// startWarpDevice поднимает AmneziaWG на готовом TUN.
func startWarpDevice(t tun.Device, c warpConf) (*device.Device, error) {
	dev := device.NewDevice(t, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	if err := dev.IpcSet(c.uapi()); err != nil {
		dev.Close()
		return nil, errors.New("настройки WARP не приняты") // текст ошибки может содержать ключ
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, err
	}
	return dev, nil
}

// warpConnect перебирает адреса, пока через туннель не вернётся ответ на проверку.
func warpConnect(ctx context.Context, dev *device.Device, t *warpTun, c warpConf) bool {
	since := time.Now().UnixNano()
	for i, ep := range c.endpoints() {
		if i > 0 {
			_ = dev.IpcSet(fmt.Sprintf("public_key=%s\nupdate_only=true\nendpoint=%s\n", c.pubHex, ep))
		}
		deadline := time.Now().Add(warpEndpointWait)
		for n := 0; time.Now().Before(deadline); n++ {
			if n%5 == 0 {
				t.ping()
			}
			select {
			case <-ctx.Done():
				return false
			case <-time.After(200 * time.Millisecond):
			}
			if t.pongAt.Load() > since {
				log.Printf("[WARP] Cloudflare отвечает: %d мс, порт %d, вариант адреса %d", t.rttMs.Load(), ep.Port(), i+1)
				return true
			}
		}
	}
	return false
}

// warpIdle — вместо TUN при проверке из «Профилей»: телефон ничего не шлёт.
type warpIdle struct{ quit chan struct{} }

func (w warpIdle) Read([]byte) (int, error)    { <-w.quit; return 0, os.ErrClosed }
func (w warpIdle) Write(b []byte) (int, error) { return len(b), nil }
func (w warpIdle) Close() error                { close(w.quit); return nil }

// warpProbe — пинг WARP без VPN: рукопожатие и ответ внутри туннеля, лучший из
// замеров; 0 — ответа нет. Первый замер включает рукопожатие, поэтому их три.
func warpProbe(ctx context.Context, link string) (int64, error) {
	c, err := parseWarpLink(link)
	if err != nil {
		return 0, err
	}
	t := newWarpTun(warpIdle{make(chan struct{})}, c.ip)
	dev, err := startWarpDevice(t, c)
	if err != nil {
		t.Close()
		return 0, err
	}
	defer dev.Close()
	if !warpConnect(ctx, dev, t, c) {
		log.Printf("[WARP] Ни один адрес не ответил за отведённое время")
		return 0, nil
	}
	best := t.rttMs.Load()
	for i := 0; i < 2; i++ {
		since := time.Now().UnixNano()
		t.ping()
		for n := 0; n < 100 && t.pongAt.Load() <= since; n++ {
			time.Sleep(10 * time.Millisecond)
		}
		if ms := t.rttMs.Load(); t.pongAt.Load() > since && (best == 0 || ms < best) {
			best = ms
		}
	}
	return max(1, best), nil
}

// runWarpMode работает до отмены ctx (STOP от приложения).
func runWarpMode(ctx context.Context, link, tunFdSock string) {
	c, err := parseWarpLink(link)
	if err != nil {
		log.Printf("[WARP] Ошибка профиля: %v", err)
		return
	}
	if tunFdSock == "" {
		log.Println("[WARP] Ошибка: -tun-fd-sock не указан")
		return
	}
	log.Println("[WARP] Подключение к Cloudflare WARP")
	printRawConfigBox(c.ip.String(), warpDNS, warpMTU)

	var tunFile *os.File
	for {
		if tunFile, err = recvTunFD(tunFdSock); err == nil {
			break
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(200 * time.Millisecond):
		}
	}
	f, err := pollableTun(tunFile)
	if err != nil {
		log.Printf("[WARP] TUN: %v", err)
		return
	}
	t := newWarpTun(f, c.ip)
	dev, err := startWarpDevice(t, c)
	if err != nil {
		t.Close()
		log.Printf("[WARP] %v", err)
		return
	}
	defer dev.Close()
	log.Println("[RAW] TUN подключён, трафик пошёл")

	for !warpConnect(ctx, dev, t, c) {
		if ctx.Err() != nil {
			return
		}
		log.Println("[WARP] Cloudflare не отвечает ни на одном адресе, повторяю")
	}
	log.Println("[ВОРКЕР #1] [READY] Туннель готов к работе ✓")
	teamsMarkReady()

	tick := time.NewTicker(3 * time.Second)
	defer tick.Stop()
	mb := func(b int64) float64 { return float64(b) / (1024 * 1024) }
	var lastRx int64
	aliveAt := time.Now()
	misses := 0
	for {
		select {
		case <-ctx.Done():
			log.Println("[WARP] Остановка")
			return
		case <-tick.C:
		}
		st := warpDeviceStats(dev)
		now := time.Now()
		if pong := time.Unix(0, t.pongAt.Load()); pong.After(aliveAt) {
			aliveAt = pong
		}
		if st.rx != lastRx {
			lastRx, aliveAt = st.rx, now
		}
		// Экран выключен: проверка раз в 2 минуты, чтобы не будить модем.
		every := warpPingEvery
		if lowPowerMode.Load() {
			every = warpPingSleep
		}
		sent := time.Unix(0, t.echoSent.Load())
		if now.Sub(sent) >= every || misses > 0 {
			if sent.After(aliveAt) {
				misses++
			} else {
				misses = 0
			}
			t.ping()
		}
		active := 1
		if misses >= warpMisses {
			active = 0
		}
		line := fmt.Sprintf("[СТАТИСТИКА] Активных: %d | Трафик: %.2f МБ | ↓%.2f МБ / ↑%.2f МБ",
			active, mb(st.rx+st.tx), mb(st.rx), mb(st.tx))
		if ms := t.rttMs.Load(); ms > 0 && active == 1 {
			line += fmt.Sprintf(" | Пинг: %d мс", ms)
		}
		log.Print(line)
		if active == 0 {
			log.Println("[WARP] Связь пропала, перебираю адреса")
			if warpConnect(ctx, dev, t, c) {
				misses = 0
			}
		}
	}
}
