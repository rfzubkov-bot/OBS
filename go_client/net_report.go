package main

// Тип сети телефона для статистики сервера (2.2.18): приложение сообщает
// «cell» / «wifi» / «other» (флаг -net-type и команда NET_TYPE <тип>). Клиент
// передаёт его полем net= в каждом рукопожатии и запросом POST /session/network
// изнутри туннеля — сразу при смене и раз в минуту.

import (
	"context"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

var (
	netTypeHint    atomic.Value // string
	netTypeChanged = make(chan struct{}, 1)
)

func normalizeNetType(s string) string {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "cell", "cellular", "mobile":
		return "cell"
	case "wifi", "wi-fi":
		return "wifi"
	case "other", "ethernet":
		return "other"
	}
	return ""
}

func currentNetType() string {
	v, _ := netTypeHint.Load().(string)
	return v
}

// setNetType — новый тип сети; true — сменился.
func setNetType(s string) bool {
	t := normalizeNetType(s)
	if t == "" || t == currentNetType() {
		return false
	}
	netTypeHint.Store(t)
	select {
	case netTypeChanged <- struct{}{}:
	default:
	}
	return true
}

// netInfo (3.0.1) — оператор («op») и белые списки («wl»: yes/no) от приложения:
// флаг -net-info и команда NET_INFO op=...&wl=... Только для карточки устройства у админа.
var netInfo atomic.Value // url.Values

func setNetInfo(q string) {
	v, err := url.ParseQuery(strings.TrimSpace(q))
	if err != nil {
		return
	}
	out := url.Values{}
	if op := strings.TrimSpace(v.Get("op")); op != "" && len(op) <= 40 {
		out.Set("op", op)
	}
	if wl := v.Get("wl"); wl == "yes" || wl == "no" {
		out.Set("wl", wl)
	}
	netInfo.Store(out)
}

// netField — поле приветствия; серверы без статистики его игнорируют.
func netField() string {
	if t := currentNetType(); t != "" {
		return "|net=" + t
	}
	return ""
}

// netReporter шлёт тип сети серверу изнутри туннеля: при смене и раз в минуту.
func netReporter(ctx context.Context, dial func(context.Context, netip.AddrPort) (net.Conn, error), dst netip.AddrPort) {
	client := &http.Client{
		Timeout: 10 * time.Second,
		Transport: &http.Transport{
			DialContext:       func(ctx context.Context, _, _ string) (net.Conn, error) { return dial(ctx, dst) },
			DisableKeepAlives: true,
		},
	}
	endpoint := "http://" + dst.String() + "/session/network"
	tick := time.NewTicker(time.Minute)
	defer tick.Stop()
	send := func() {
		t := currentNetType()
		v := url.Values{}
		if t != "" {
			v.Set("net", t)
		}
		// 2.2.71: живые потоки и потери — админ видит их в карточке ключа.
		if s := liveStats.Load(); s != nil {
			v.Set("tcp", strconv.Itoa(int(s.ActiveTCP.Load())))
			v.Set("udp", strconv.Itoa(int(s.ActiveUDP.Load())))
			v.Set("direct", strconv.Itoa(int(s.ActiveDirect.Load())))
		}
		if info, ok := netInfo.Load().(url.Values); ok {
			for k := range info {
				v.Set(k, info.Get(k))
			}
		}
		if p, ok := losses.recentPercent(); ok {
			v.Set("loss", strconv.FormatFloat(p, 'f', 1, 64))
		}
		if len(v) == 0 {
			return
		}
		resp, err := client.PostForm(endpoint, v)
		if err != nil {
			return
		}
		resp.Body.Close()
	}
	// Первый раз — когда туннель уже поднялся.
	first := time.NewTimer(5 * time.Second)
	defer first.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-first.C:
			send()
		case <-netTypeChanged:
			log.Printf("[СЕТЬ] Тип сети для статистики: %s", currentNetType())
			send()
		case <-tick.C:
			send()
		}
	}
}
