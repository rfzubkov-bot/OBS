package main

import (
	"net"
	"strings"
	"sync/atomic"
	"syscall"
)

// 2.2.63: Wi‑Fi подключён, но интернета нет (отчёт S942B 28.12: 12 минут без связи), а Android
// не перешёл на мобильную сам. Приложение держит мобильную сеть (requestNetwork) и передаёт её
// handle флагом -net-handle; все сокеты клиента к внешним адресам привязываются к ней.
// 0 — сеть по умолчанию.
var boundNetHandle atomic.Uint64

// netControl — Control для net.Dialer / net.ListenConfig: привязка сокета к выбранной сети.
// Локальные адреса (мост, SOCKS, 127.0.0.1) не трогает.
func netControl(network, address string, c syscall.RawConn) error {
	h := boundNetHandle.Load()
	if h == 0 || isLoopbackAddress(address) {
		return nil
	}
	var bindErr error
	if err := c.Control(func(fd uintptr) { bindErr = bindFDToNetwork(h, fd) }); err != nil {
		return err
	}
	return bindErr
}

func isLoopbackAddress(address string) bool {
	host := address
	if h, _, err := net.SplitHostPort(address); err == nil {
		host = h
	}
	host = strings.Trim(host, "[]")
	if host == "localhost" {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

// boundDialer добавляет привязку к сети к готовому Dialer (если своей Control нет).
func boundDialer(d net.Dialer) net.Dialer {
	if d.Control == nil {
		d.Control = netControl
	}
	return d
}
