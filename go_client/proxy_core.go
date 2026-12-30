// SPDX-License-Identifier: MIT
// proxy_core.go — VLESS / VMess / Trojan / Shadowsocks keys.
//
// Xray-core runs the key with a local SOCKS5 inbound; tun2socks turns the Android
// TUN fd into connections to that SOCKS5. The TUN fd comes the same way as in RAW
// mode: the client prints a "RAW Конфиг" box, the app builds the VPN interface
// and hands the fd over the unix socket. OBS runs in its own process, which the
// VPN excludes, so Xray reaches the server directly.

package main

import (
	"bytes"
	"context"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/xjasonlyu/tun2socks/v2/engine"
	"github.com/xjasonlyu/tun2socks/v2/tunnel/statistic"
	"golang.org/x/net/proxy"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf/serial"

	// Xray parts the keys need (instead of the whole distro: smaller binary).
	_ "github.com/xtls/xray-core/app/dispatcher"
	_ "github.com/xtls/xray-core/app/log"
	_ "github.com/xtls/xray-core/app/policy"
	_ "github.com/xtls/xray-core/app/proxyman/inbound"
	_ "github.com/xtls/xray-core/app/proxyman/outbound"
	_ "github.com/xtls/xray-core/app/router"
	_ "github.com/xtls/xray-core/proxy/freedom"
	_ "github.com/xtls/xray-core/proxy/http"
	_ "github.com/xtls/xray-core/proxy/hysteria"
	_ "github.com/xtls/xray-core/proxy/shadowsocks"
	_ "github.com/xtls/xray-core/proxy/socks"
	_ "github.com/xtls/xray-core/proxy/trojan"
	_ "github.com/xtls/xray-core/proxy/vless/outbound"
	_ "github.com/xtls/xray-core/proxy/vmess/outbound"
	_ "github.com/xtls/xray-core/transport/internet/grpc"
	_ "github.com/xtls/xray-core/transport/internet/headers/http"
	_ "github.com/xtls/xray-core/transport/internet/headers/noop"
	_ "github.com/xtls/xray-core/transport/internet/httpupgrade"
	_ "github.com/xtls/xray-core/transport/internet/hysteria"
	_ "github.com/xtls/xray-core/transport/internet/kcp"
	_ "github.com/xtls/xray-core/transport/internet/reality"
	_ "github.com/xtls/xray-core/transport/internet/splithttp"
	_ "github.com/xtls/xray-core/transport/internet/raw"
	_ "github.com/xtls/xray-core/transport/internet/tls"
	_ "github.com/xtls/xray-core/transport/internet/websocket"
)

const (
	proxyTunIP  = "10.72.0.2"
	proxyTunDNS = "1.1.1.1,8.8.8.8"
	proxyTunMTU = 1500
	// Real delay through the key, like v2rayNG's "real ping".
	proxyPingURL   = "http://cp.cloudflare.com/generate_204"
	proxyPingEvery = 15 * time.Second
)

func freeLocalPort() (int, error) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	defer l.Close()
	return l.Addr().(*net.TCPAddr).Port, nil
}

// printRawConfigBox: the app builds the VPN interface from this box.
func printRawConfigBox(ip, dns string, mtu int) {
	var box strings.Builder
	box.WriteString("\n╔══════════════ RAW Конфиг ══════════════╗\n")
	fmt.Fprintf(&box, "║ %-40s ║\n", "IP = "+ip)
	fmt.Fprintf(&box, "║ %-40s ║\n", "DNS = "+dns)
	fmt.Fprintf(&box, "║ %-40s ║\n", "MTU = "+strconv.Itoa(mtu))
	box.WriteString("╚══════════════════════════════════════╝\n")
	os.Stdout.WriteString(box.String())
}

// runProxyMode blocks until ctx is done (STOP from the app).
func runProxyMode(ctx context.Context, link, tunFdSock string, bridgeSocks ...string) {
	bridge := ""
	if len(bridgeSocks) > 0 {
		bridge = bridgeSocks[0]
	}
	outbound, server, err := parseProxyLink(link)
	if err != nil {
		log.Printf("[PROXY] Ошибка ключа: %v", err)
		return
	}
	name := server.Name
	if name == "" {
		name = server.Host
	}
	log.Printf("[PROXY] Ключ %s: %s (%s:%d)", strings.ToUpper(server.Protocol), name, server.Host, server.Port)

	socksPort, err := freeLocalPort()
	if err != nil {
		log.Printf("[PROXY] Нет свободного порта: %v", err)
		return
	}
	if bridge != "" {
		// Bridge: the key's server is reached through the WDTT tunnel (VK TURN →
		// own server); wait until its local SOCKS5 is up.
		log.Printf("[PROXY] Мост: ключ подключается через туннель WDTT (%s), жду его…", bridge)
		deadline := time.Now().Add(120 * time.Second)
		for {
			c, err := net.DialTimeout("tcp", bridge, time.Second)
			if err == nil {
				c.Close()
				break
			}
			if time.Now().After(deadline) {
				log.Printf("[PROXY] Мост: туннель WDTT не поднялся за 2 минуты")
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(500 * time.Millisecond):
			}
		}
		log.Printf("[PROXY] Мост: туннель WDTT готов")
	}
	cfgJSON, err := xrayConfigJSON(outbound, socksPort, bridge)
	if err != nil {
		log.Printf("[PROXY] Конфиг Xray: %v", err)
		return
	}
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(cfgJSON))
	if err != nil {
		log.Printf("[PROXY] Xray не принял ключ: %v", err)
		return
	}
	instance, err := core.New(cfg)
	if err != nil {
		log.Printf("[PROXY] Xray не запустился: %v", err)
		return
	}
	if err := instance.Start(); err != nil {
		log.Printf("[PROXY] Xray не запустился: %v", err)
		return
	}
	defer instance.Close()
	log.Printf("[PROXY] Xray запущен, локальный SOCKS5 127.0.0.1:%d", socksPort)

	// First check before the VPN goes up: a dead key should say so, not hang.
	var pingMs atomic.Int64
	var lastOK atomic.Int64
	if ms, err := proxyRealPing(ctx, socksPort); err != nil {
		log.Printf("[PROXY] Проверка ключа не прошла: %v — всё равно поднимаю VPN", err)
	} else {
		pingMs.Store(ms)
		lastOK.Store(time.Now().UnixNano())
		log.Printf("[PROXY] Ключ работает, задержка %d мс", ms)
	}

	// The app builds the VPN interface from this box (same as RAW mode).
	printRawConfigBox(proxyTunIP, proxyTunDNS, proxyTunMTU)

	if tunFdSock == "" {
		log.Println("[PROXY] Ошибка: -tun-fd-sock не указан")
		return
	}
	var tunFile *os.File
	for {
		tunFile, err = recvTunFD(tunFdSock)
		if err == nil {
			break
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(200 * time.Millisecond):
		}
	}
	defer tunFile.Close()

	engine.Insert(&engine.Key{
		MTU:      proxyTunMTU,
		Proxy:    fmt.Sprintf("socks5://%s:%s@127.0.0.1:%d", localSocksAuth.user, localSocksAuth.pass, socksPort),
		Device:   fmt.Sprintf("fd://%d", tunFile.Fd()),
		LogLevel: "error",
		// Idle UDP flows (DNS, QUIC) are dropped after a minute.
		UDPTimeout: time.Minute,
	})
	engine.Start()
	defer engine.Stop()
	log.Println("[RAW] TUN подключён, трафик пошёл")
	log.Println("[ВОРКЕР #1] [READY] Туннель готов к работе ✓")
	teamsMarkReady()

	go func() {
		t := time.NewTicker(proxyPingEvery)
		defer t.Stop()
		fails := 0
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
			}
			if lowPowerMode.Load() && fails == 0 {
				continue // screen off: let the radio sleep
			}
			ms, err := proxyRealPing(ctx, socksPort)
			if err != nil {
				fails++
				if fails == 1 || fails%4 == 0 {
					log.Printf("[PROXY] Сервер ключа не отвечает (%d раз подряд): %v", fails, err)
				}
				continue
			}
			if fails > 0 {
				log.Printf("[PROXY] Сервер ключа снова отвечает")
			}
			fails = 0
			pingMs.Store(ms)
			lastOK.Store(time.Now().UnixNano())
		}
	}()

	t := time.NewTicker(3 * time.Second)
	defer t.Stop()
	started := time.Now()
	var lastDown int64
	var lastTrafficAt time.Time
	for {
		select {
		case <-ctx.Done():
			log.Println("[PROXY] Остановка")
			return
		case <-t.C:
		}
		// Totals since the start: Now() is only the last second (the app needs totals).
		snap := statistic.DefaultManager.Snapshot()
		up, down := snap.UploadTotal, snap.DownloadTotal
		mb := func(b int64) float64 { return float64(b) / (1024 * 1024) }
		now := time.Now()
		if down != lastDown {
			lastDown = down
			lastTrafficAt = now
		}
		active := 0
		// "Active" while the key answered recently or data comes through it. A slow
		// key fails the 10 s check now and then; with 0 the app shows "restoring"
		// and hides traffic and ping, and may reconnect a working key.
		ok := lastOK.Load()
		switch {
		case ok > 0 && now.Sub(time.Unix(0, ok)) < 4*proxyPingEvery+5*time.Second:
			active = 1
		case !lastTrafficAt.IsZero() && now.Sub(lastTrafficAt) < 30*time.Second:
			active = 1
		case ok > 0 && lowPowerMode.Load():
			active = 1
		case now.Sub(started) < 45*time.Second:
			active = 1 // the first checks of a slow key are still running
		}
		line := fmt.Sprintf("[СТАТИСТИКА] Активных: %d | Трафик: %.2f МБ | ↓%.2f МБ / ↑%.2f МБ", active, mb(up+down), mb(down), mb(up))
		if ms := pingMs.Load(); ms > 0 && active == 1 {
			line += fmt.Sprintf(" | Пинг: %d мс", ms)
		}
		log.Print(line)
	}
}

// proxyRealPing: an HTTP request through the key; time to the response.
func proxyRealPing(ctx context.Context, socksPort int) (int64, error) {
	dialer, err := proxy.SOCKS5("tcp", fmt.Sprintf("127.0.0.1:%d", socksPort),
		&proxy.Auth{User: localSocksAuth.user, Password: localSocksAuth.pass}, proxy.Direct)
	if err != nil {
		return 0, err
	}
	cd, _ := dialer.(proxy.ContextDialer)
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			if cd != nil {
				return cd.DialContext(ctx, network, addr)
			}
			return dialer.Dial(network, addr)
		},
		DisableKeepAlives: true,
	}
	defer tr.CloseIdleConnections()
	c := &http.Client{Transport: tr, Timeout: 10 * time.Second}
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, proxyPingURL, nil)
	start := time.Now()
	resp, err := c.Do(req)
	if err != nil {
		return 0, err
	}
	resp.Body.Close()
	ms := time.Since(start).Milliseconds()
	if ms <= 0 {
		ms = 1
	}
	return ms, nil
}
