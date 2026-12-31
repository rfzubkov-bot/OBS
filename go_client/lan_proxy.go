package main

// 3.0.8: один порт прокси для своей сети — SOCKS5 и HTTP (телевизоры и ноутбуки
// чаще умеют только HTTP). Протокол узнаётся по первому байту.

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/base64"
	"io"
	"log"
	"net"
	"net/http"
	"strings"
	"time"
)

type dialFunc func(ctx context.Context, network, addr string) (net.Conn, error)

type bufConn struct {
	net.Conn
	r *bufio.Reader
}

func (c *bufConn) Read(p []byte) (int, error) { return c.r.Read(p) }

// chanListener отдаёт http.Server соединения, отобранные из общего порта.
type chanListener struct {
	conns chan net.Conn
	done  <-chan struct{}
	addr  net.Addr
}

func (l *chanListener) Accept() (net.Conn, error) {
	select {
	case c := <-l.conns:
		return c, nil
	case <-l.done:
		return nil, net.ErrClosed
	}
}

func (l *chanListener) Close() error   { return nil }
func (l *chanListener) Addr() net.Addr { return l.addr }

// serveProxyPort принимает соединения: 0x05 — SOCKS5, остальное — HTTP.
func serveProxyPort(ctx context.Context, ln net.Listener, socks func(net.Conn) error, httpHandler http.Handler) error {
	hl := &chanListener{conns: make(chan net.Conn), done: ctx.Done(), addr: ln.Addr()}
	hs := &http.Server{Handler: httpHandler, ReadHeaderTimeout: 30 * time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	go hs.Serve(hl)
	defer hs.Close()
	for {
		conn, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		go func() {
			conn.SetReadDeadline(time.Now().Add(30 * time.Second))
			r := bufio.NewReader(conn)
			first, err := r.Peek(1)
			if err != nil {
				conn.Close()
				return
			}
			conn.SetReadDeadline(time.Time{})
			bc := &bufConn{Conn: conn, r: r}
			if first[0] == 0x05 {
				_ = socks(bc)
				return
			}
			select {
			case hl.conns <- bc:
			case <-ctx.Done():
				conn.Close()
			}
		}()
	}
}

// httpProxy — HTTP-прокси: CONNECT для HTTPS и обычные запросы.
type httpProxy struct {
	dial dialFunc
	auth string // «Basic …», пусто — без пароля
	rt   *http.Transport
}

func newHTTPProxy(dial dialFunc, authEnabled bool, user, pass string) *httpProxy {
	p := &httpProxy{dial: dial, rt: &http.Transport{DialContext: dial, MaxIdleConns: 16, IdleConnTimeout: time.Minute}}
	if authEnabled {
		p.auth = "Basic " + base64.StdEncoding.EncodeToString([]byte(user+":"+pass))
	}
	return p
}

var hopHeaders = []string{"Connection", "Proxy-Connection", "Keep-Alive", "Proxy-Authenticate", "Proxy-Authorization", "Te", "Trailer", "Transfer-Encoding", "Upgrade"}

func (p *httpProxy) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if p.auth != "" && subtle.ConstantTimeCompare([]byte(r.Header.Get("Proxy-Authorization")), []byte(p.auth)) != 1 {
		w.Header().Set("Proxy-Authenticate", `Basic realm="obs"`)
		http.Error(w, "proxy auth required", http.StatusProxyAuthRequired)
		return
	}
	if r.Method == http.MethodConnect {
		p.connect(w, r)
		return
	}
	if r.URL.Scheme != "http" || r.URL.Host == "" {
		http.Error(w, "not a proxy request", http.StatusBadRequest)
		return
	}
	out := r.Clone(r.Context())
	out.RequestURI = ""
	for _, h := range hopHeaders {
		out.Header.Del(h)
	}
	resp, err := p.rt.RoundTrip(out)
	if err != nil {
		http.Error(w, "no connection", http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()
	for k, v := range resp.Header {
		if !strings.EqualFold(k, "Connection") {
			w.Header()[k] = v
		}
	}
	w.WriteHeader(resp.StatusCode)
	_, _ = io.Copy(w, resp.Body)
}

func (p *httpProxy) connect(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	up, err := p.dial(ctx, "tcp", r.Host)
	if err != nil {
		http.Error(w, "no connection", http.StatusBadGateway)
		return
	}
	defer up.Close()
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "unsupported", http.StatusInternalServerError)
		return
	}
	conn, buf, err := hj.Hijack()
	if err != nil {
		return
	}
	defer conn.Close()
	if _, err := conn.Write([]byte("HTTP/1.1 200 Connection established\r\n\r\n")); err != nil {
		return
	}
	done := make(chan struct{}, 2)
	go func() { _, _ = io.Copy(up, buf); done <- struct{}{} }()
	go func() { _, _ = io.Copy(conn, up); done <- struct{}{} }()
	<-done
}
