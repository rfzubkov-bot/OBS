package main

// Проверка и скачивание обновлений приложения через туннель.
//
// Приложение исключено из собственного VPN (см. api_tunnel.go), поэтому до
// GitHub оно ходит напрямую, а в мобильных сетях с белыми списками этот путь
// закрыт. Здесь клиент открывает локальный HTTP-прокси (только CONNECT, только
// 127.0.0.1) и ведёт каждое соединение внутри туннеля через стек api_tunnel.go.
// Прокси пускает только к адресам релизов GitHub на порт 443: это не общий
// выход в туннель для любых приложений устройства.

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"time"
)

// releaseHosts — куда ходит проверка обновлений: API релизов, страница
// скачивания и хранилища файлов релизов, на которые она перенаправляет.
var releaseHosts = map[string]bool{
	"api.github.com":                       true,
	"github.com":                           true,
	"objects.githubusercontent.com":        true,
	"release-assets.githubusercontent.com": true,
	// 2.2.60: регистрация профиля WARP, когда оператор закрыл этот адрес.
	"api.cloudflareclient.com": true,
	// 3.0.7: обновление списка российских сайтов.
	"raw.githubusercontent.com": true,
	// 3.0.7: «Проверка сайтов» — без этих имён все сайты «через туннель» не открывались.
	"www.youtube.com":   true,
	"www.instagram.com": true,
	"web.telegram.org":  true,
	"discord.com":       true,
	"www.google.com":    true,
	"vk.com":            true,
	"ya.ru":             true,
}

// releaseTarget — разрешён ли CONNECT на адрес вида host:port.
func releaseTarget(hostport string) (string, bool) {
	host, port, err := net.SplitHostPort(hostport)
	if err != nil || port != "443" {
		return "", false
	}
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	return host, releaseHosts[host]
}

// tunnelDNS — DNS-серверы, к которым resolver ходит по TCP внутри туннеля,
// если системный DNS имя не разрешил.
var tunnelDNS = []netip.AddrPort{
	netip.MustParseAddrPort("1.1.1.1:53"),
	netip.MustParseAddrPort("8.8.8.8:53"),
}

// lookupViaTunnel разрешает имя: сначала системным DNS (в сетях с белыми
// списками он обычно работает), затем DNS по TCP внутри туннеля.
func lookupViaTunnel(ctx context.Context, host string, dial func(context.Context, netip.AddrPort) (net.Conn, error)) (netip.Addr, error) {
	sysCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
	addrs, err := net.DefaultResolver.LookupNetIP(sysCtx, "ip4", host)
	cancel()
	if err == nil && len(addrs) > 0 {
		return addrs[0].Unmap(), nil
	}
	var lastErr error = err
	for _, dns := range tunnelDNS {
		r := &net.Resolver{
			PreferGo: true,
			// Соединение не PacketConn: resolver сам говорит по нему DNS поверх TCP.
			Dial: func(ctx context.Context, _, _ string) (net.Conn, error) { return dial(ctx, dns) },
		}
		tCtx, cancel := context.WithTimeout(ctx, 6*time.Second)
		addrs, err := r.LookupNetIP(tCtx, "ip4", host)
		cancel()
		if err == nil && len(addrs) > 0 {
			return addrs[0].Unmap(), nil
		}
		lastErr = err
	}
	return netip.Addr{}, fmt.Errorf("имя %s не разрешилось: %v", host, lastErr)
}

// releaseLookup — как разрешается имя; подменяется в тестах.
var releaseLookup = lookupViaTunnel

// serveReleaseProxy принимает CONNECT на listenAddr и ведёт соединение к
// адресу релизов GitHub внутри туннеля через dial.
func serveReleaseProxy(ctx context.Context, listenAddr string, dial func(context.Context, netip.AddrPort) (net.Conn, error)) error {
	if !strings.HasPrefix(listenAddr, "127.0.0.1:") {
		return fmt.Errorf("адрес прокси обновлений должен быть 127.0.0.1:порт, получен %q", listenAddr)
	}
	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return err
	}
	go func() {
		<-ctx.Done()
		ln.Close()
	}()
	log.Printf("[UPDATE] Проверка обновлений через туннель: %s", listenAddr)
	for {
		c, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		go handleReleaseConnect(ctx, c, dial)
	}
}

func handleReleaseConnect(ctx context.Context, local net.Conn, dial func(context.Context, netip.AddrPort) (net.Conn, error)) {
	defer local.Close()
	_ = local.SetReadDeadline(time.Now().Add(15 * time.Second))
	br := bufio.NewReader(local)
	req, err := http.ReadRequest(br)
	if err != nil {
		return
	}
	if req.Method != http.MethodConnect {
		io.WriteString(local, "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n")
		return
	}
	host, ok := releaseTarget(req.Host)
	if !ok {
		log.Printf("[UPDATE] Адрес не для обновлений, отклонён: %s", req.Host)
		io.WriteString(local, "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
		return
	}
	ip, err := releaseLookup(ctx, host, dial)
	if err != nil {
		log.Printf("[UPDATE] %v", err)
		io.WriteString(local, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
		return
	}
	dctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	remote, err := dial(dctx, netip.AddrPortFrom(ip, 443))
	cancel()
	if err != nil {
		log.Printf("[UPDATE] Соединение с %s через туннель не установлено: %v", host, err)
		io.WriteString(local, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
		return
	}
	defer remote.Close()
	_ = local.SetReadDeadline(time.Time{})
	if _, err := io.WriteString(local, "HTTP/1.1 200 Connection established\r\n\r\n"); err != nil {
		return
	}
	var wg sync.WaitGroup
	wg.Add(2)
	// Байты, которые клиент успел прислать вслед за CONNECT, уже в br.
	go func() { defer wg.Done(); io.Copy(remote, br); closeWrite(remote) }()
	go func() { defer wg.Done(); io.Copy(local, remote); closeWrite(local) }()
	wg.Wait()
}
