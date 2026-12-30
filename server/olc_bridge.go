// SPDX-License-Identifier: GPL-3.0-only

package main

// Мост канала «МТС Линк»: olcRTC на этом же сервере открывает TCP сюда
// (OLCRTC_ALLOW_TARGET), а мост раскладывает кадры клиента в датаграммы
// своему UDP-входу. Формат — go_client/olc_link.go. Слушаем только loopback.

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"slices"
	"strconv"
	"time"
)

const olcBridgeIdle = 3 * time.Minute

// startOlcBridge слушает listen (только 127.0.0.1) и пускает клиентов лишь на порты ports.
func startOlcBridge(ctx context.Context, listen string, ports []int) (net.Addr, error) {
	host, _, err := net.SplitHostPort(listen)
	if err != nil {
		return nil, err
	}
	if ip := net.ParseIP(host); ip == nil || !ip.IsLoopback() {
		return nil, fmt.Errorf("мост МТС Линк слушает только loopback, не %q", listen)
	}
	l, err := net.Listen("tcp", listen)
	if err != nil {
		return nil, err
	}
	context.AfterFunc(ctx, func() { l.Close() })
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				if ctx.Err() != nil {
					return
				}
				log.Printf("[МТС ЛИНК] accept: %v", err)
				time.Sleep(time.Second)
				continue
			}
			go serveOlcConn(ctx, c, ports)
		}
	}()
	return l.Addr(), nil
}

func serveOlcConn(ctx context.Context, c net.Conn, ports []int) {
	defer c.Close()
	stop := context.AfterFunc(ctx, func() { c.Close() })
	defer stop()

	var head [2]byte
	_ = c.SetReadDeadline(time.Now().Add(olcBridgeIdle))
	if _, err := io.ReadFull(c, head[:]); err != nil {
		return
	}
	port := int(binary.BigEndian.Uint16(head[:]))
	if !slices.Contains(ports, port) {
		log.Printf("[МТС ЛИНК] порт %d не из своих входов — отказ", port)
		return
	}
	u, err := net.Dial("udp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if err != nil {
		return
	}
	defer u.Close()

	go func() {
		defer c.Close()
		buf := make([]byte, 2+0xffff)
		for {
			n, err := u.Read(buf[2:])
			if err != nil {
				return
			}
			binary.BigEndian.PutUint16(buf, uint16(n))
			_ = c.SetWriteDeadline(time.Now().Add(30 * time.Second))
			if _, err := c.Write(buf[:2+n]); err != nil {
				return
			}
		}
	}()

	buf := make([]byte, 0xffff)
	for {
		_ = c.SetReadDeadline(time.Now().Add(olcBridgeIdle))
		if _, err := io.ReadFull(c, head[:]); err != nil {
			return
		}
		n := int(binary.BigEndian.Uint16(head[:]))
		if _, err := io.ReadFull(c, buf[:n]); err != nil {
			return
		}
		// ECONNREFUSED от UDP-входа (перезапуск) — не повод рвать соединение.
		_, _ = u.Write(buf[:n])
	}
}
