package main

import (
	"context"
	"io"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"
)

const warpTestLink = "warp://AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE@127.0.0.1:2408?pub=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAI&ip=172.16.0.2#WARP"

func TestParseWarpLink(t *testing.T) {
	c, err := parseWarpLink(warpTestLink)
	if err != nil || c.ip.String() != "172.16.0.2" || c.endpoint.Port() != 2408 {
		t.Fatalf("%+v %v", c, err)
	}
	if !isWarpLink(warpTestLink) || isWarpLink("vless://x") {
		t.Fatal("схема")
	}
	eps := c.endpoints()
	if len(eps) != 4*(1+len(warpHosts)) || eps[0] != c.endpoint {
		t.Fatalf("адреса: %v", eps)
	}
	u := c.uapi()
	for _, k := range []string{"\ns1=", "\nh1=", "\ns4="} {
		if strings.Contains(u, k) {
			t.Fatalf("WARP не понимает %q", k)
		}
	}
	for _, bad := range []string{"warp://x@1.1.1.1:1", "warp://", strings.Replace(warpTestLink, "ip=172", "ip=z", 1)} {
		if _, err := parseWarpLink(bad); err == nil || strings.Contains(err.Error(), "AAAA") {
			t.Fatalf("%q: %v", bad, err)
		}
	}
}

type warpPipe struct {
	toPhone chan []byte
	quit    chan struct{}
}

func (p *warpPipe) Read([]byte) (int, error) { <-p.quit; return 0, io.EOF }
func (p *warpPipe) Write(b []byte) (int, error) {
	p.toPhone <- append([]byte(nil), b...)
	return len(b), nil
}
func (p *warpPipe) Close() error { close(p.quit); return nil }

func TestWarpTunEcho(t *testing.T) {
	p := &warpPipe{toPhone: make(chan []byte, 4), quit: make(chan struct{})}
	tn := newWarpTun(p, netip.MustParseAddr("172.16.0.2"))
	defer tn.Close()
	tn.ping()
	bufs, sizes := [][]byte{make([]byte, 100)}, []int{0}
	n, err := tn.Read(bufs, sizes, 16)
	if n != 1 || err != nil || sizes[0] != 28 {
		t.Fatal(n, sizes, err)
	}
	q := bufs[0][16:44]
	if inetSum(q[:20]) != 0 || inetSum(q[20:]) != 0 {
		t.Fatal("контрольная сумма")
	}
	r := append([]byte(nil), q...)
	copy(r[12:16], q[16:20])
	copy(r[16:20], q[12:16])
	r[20] = 0
	other := append([]byte(nil), r...)
	other[24]++ // чужой ping телефона
	if _, err := tn.Write([][]byte{r, other}, 0); err != nil {
		t.Fatal(err)
	}
	if tn.pongAt.Load() == 0 || tn.rttMs.Load() < 1 {
		t.Fatal("ответ не засчитан")
	}
	if len(p.toPhone) != 1 {
		t.Fatalf("телефон должен получить только свой пакет: %d", len(p.toPhone))
	}
}

func TestWarpProbeNoAnswer(t *testing.T) {
	if _, err := warpProbe(context.Background(), "warp://"); err == nil {
		t.Fatal("неверная ссылка принята")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	if ms, err := warpProbe(ctx, warpTestLink); ms != 0 || err != nil {
		t.Fatalf("ответа нет, а пинг %d мс, %v", ms, err)
	}
}

// Настоящий WARP: OBS_WARP_LINK_FILE — файл со ссылкой тестового аккаунта.
func TestWarpLive(t *testing.T) {
	file := os.Getenv("OBS_WARP_LINK_FILE")
	if file == "" {
		t.Skip("нет тестового аккаунта")
	}
	b, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	c, err := parseWarpLink(string(b))
	if err != nil {
		t.Fatal(err)
	}
	p := &warpPipe{toPhone: make(chan []byte, 64), quit: make(chan struct{})}
	tn := newWarpTun(p, c.ip)
	dev, err := startWarpDevice(tn, c)
	if err != nil {
		t.Fatal(err)
	}
	defer dev.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	if !warpConnect(ctx, dev, tn, c) {
		t.Fatal("WARP не ответил")
	}
	st := warpDeviceStats(dev)
	dev.Close()
	ms, err := warpProbe(ctx, string(b))
	if err != nil || ms < 1 {
		t.Fatalf("проверка из «Профилей»: %d мс, %v", ms, err)
	}
	t.Logf("проверка из «Профилей»: %d мс", ms)
	t.Logf("ответ %d мс, принято %d, отправлено %d", tn.rttMs.Load(), st.rx, st.tx)
}
