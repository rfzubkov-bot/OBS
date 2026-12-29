package main

import (
	"io"
	"net"
	"strings"
	"testing"
)

func roundTrip(t *testing.T, req, key string) (string, bool) {
	t.Helper()
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	go func() { io.WriteString(a, req) }()
	r, ok := checkAPIKey(b, key)
	if !ok {
		return "", false
	}
	buf := make([]byte, len(req))
	n, _ := io.ReadAtLeast(r, buf, 1)
	return string(buf[:n]), true
}

func TestAPIKeyRequired(t *testing.T) {
	if _, ok := roundTrip(t, "GET /api/x HTTP/1.1\r\nHost: a\r\n\r\n", "k1"); ok {
		t.Fatal("запрос без ключа пропущен")
	}
	if _, ok := roundTrip(t, "GET /api/x HTTP/1.1\r\nX-Obs-Key: bad\r\n\r\n", "k1"); ok {
		t.Fatal("неверный ключ пропущен")
	}
	got, ok := roundTrip(t, "POST /api/x HTTP/1.1\r\nHost: a\r\nx-obs-key: k1\r\nContent-Length: 3\r\n\r\nabc", "k1")
	if !ok {
		t.Fatal("верный ключ не пропущен")
	}
	if strings.Contains(strings.ToLower(got), "x-obs-key") || !strings.HasPrefix(got, "POST /api/x") || !strings.HasSuffix(got, "abc") {
		t.Fatalf("серверу ушло не то: %q", got)
	}
}

func TestXrayInboundHasPassword(t *testing.T) {
	cfg, err := xrayConfigJSON(map[string]any{"protocol": "freedom"}, 1234)
	if err != nil {
		t.Fatal(err)
	}
	s := string(cfg)
	if strings.Contains(s, "noauth") || !strings.Contains(s, localSocksAuth.pass) {
		t.Fatalf("SOCKS Xray без пароля: %s", s)
	}
}
