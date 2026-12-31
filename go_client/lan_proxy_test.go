package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
)

func TestHTTPProxyPort(t *testing.T) {
	site := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "ok") }))
	defer site.Close()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer func() { cancel(); ln.Close() }()
	var d net.Dialer
	go serveProxyPort(ctx, ln, func(c net.Conn) error { return c.Close() }, newHTTPProxy(d.DialContext, true, "u", "p"))

	get := func(user *url.Userinfo) int {
		client := &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(&url.URL{Scheme: "http", Host: ln.Addr().String(), User: user})}}
		resp, err := client.Get(site.URL)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		return resp.StatusCode
	}
	if code := get(url.UserPassword("u", "p")); code != 200 {
		t.Fatal(code)
	}
	if code := get(nil); code != http.StatusProxyAuthRequired {
		t.Fatal(code)
	}
}
