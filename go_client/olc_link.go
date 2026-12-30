// SPDX-License-Identifier: GPL-3.0-only

package main

// Канал «МТС Линк»: вместо TURN пакеты идут кадрами по TCP через локальный
// SOCKS5 olcRTC (телефон и сервер — гости одной встречи). На сервере их
// принимает мост olc_bridge.go и отдаёт своему UDP-входу, поэтому ключи,
// настройки и статистика те же, что у прямого пути.
//
// Кадр: 2 байта длины (big-endian) и датаграмма. Первые 2 байта соединения —
// UDP-порт сервера, которому предназначены датаграммы.

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"sync"
	"time"
)

var (
	olcSocks  string // адрес SOCKS5 olcRTC; пусто — канал выключен
	olcBridge int    // порт моста на сервере (127.0.0.1)
)

func olcMode() bool { return olcSocks != "" }

// socksConnect открывает TCP через SOCKS5 без авторизации к 127.0.0.1:port на той стороне.
func socksConnect(ctx context.Context, proxy string, port int) (net.Conn, error) {
	var d net.Dialer
	c, err := d.DialContext(ctx, "tcp", proxy)
	if err != nil {
		return nil, err
	}
	_ = c.SetDeadline(time.Now().Add(20 * time.Second))
	req := []byte{5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1, byte(port >> 8), byte(port)}
	reply := make([]byte, 12) // выбор метода (2) и ответ CONNECT с IPv4 (10)
	if _, err = c.Write(req[:3]); err == nil {
		if _, err = io.ReadFull(c, reply[:2]); err == nil && reply[1] != 0 {
			err = errors.New("SOCKS5: нужна авторизация")
		}
	}
	if err == nil {
		if _, err = c.Write(req[3:]); err == nil {
			if _, err = io.ReadFull(c, reply[2:]); err == nil && reply[3] != 0 {
				err = fmt.Errorf("SOCKS5: отказ %d", reply[3])
			}
		}
	}
	if err != nil {
		c.Close()
		return nil, err
	}
	_ = c.SetDeadline(time.Time{})
	return c, nil
}

// olcPacketConn — net.PacketConn поверх кадров. Читает отдельная горутина:
// дедлайн чтения не должен разрывать кадр посередине.
type olcPacketConn struct {
	conn net.Conn
	peer net.Addr
	in   chan []byte
	done chan struct{}
	once sync.Once

	wmu sync.Mutex

	dmu      sync.Mutex
	deadline time.Time
	changed  chan struct{}
}

func dialOlc(ctx context.Context, peer *net.UDPAddr) (net.PacketConn, error) {
	c, err := socksConnect(ctx, olcSocks, olcBridge)
	if err != nil {
		return nil, fmt.Errorf("МТС Линк: %w", err)
	}
	return newOlcPacketConn(c, peer)
}

func newOlcPacketConn(c net.Conn, peer *net.UDPAddr) (*olcPacketConn, error) {
	if _, err := c.Write([]byte{byte(peer.Port >> 8), byte(peer.Port)}); err != nil {
		c.Close()
		return nil, fmt.Errorf("МТС Линк: %w", err)
	}
	p := &olcPacketConn{conn: c, peer: peer, in: make(chan []byte, 256),
		done: make(chan struct{}), changed: make(chan struct{})}
	go p.readLoop()
	return p, nil
}

func (p *olcPacketConn) readLoop() {
	defer p.Close()
	var head [2]byte
	for {
		if _, err := io.ReadFull(p.conn, head[:]); err != nil {
			return
		}
		b := make([]byte, binary.BigEndian.Uint16(head[:]))
		if _, err := io.ReadFull(p.conn, b); err != nil {
			return
		}
		select {
		case p.in <- b:
		case <-p.done:
			return
		}
	}
}

func (p *olcPacketConn) ReadFrom(out []byte) (int, net.Addr, error) {
	for {
		p.dmu.Lock()
		deadline, changed := p.deadline, p.changed
		p.dmu.Unlock()
		var timeout <-chan time.Time
		if !deadline.IsZero() {
			d := time.Until(deadline)
			if d <= 0 {
				return 0, nil, os.ErrDeadlineExceeded
			}
			timeout = time.After(d)
		}
		select {
		case b := <-p.in:
			return copy(out, b), p.peer, nil
		case <-p.done:
			return 0, nil, net.ErrClosed
		case <-timeout:
			return 0, nil, os.ErrDeadlineExceeded
		case <-changed:
		}
	}
}

func (p *olcPacketConn) WriteTo(b []byte, _ net.Addr) (int, error) {
	if len(b) > 0xffff {
		return 0, errors.New("МТС Линк: пакет слишком велик")
	}
	frame := make([]byte, 2+len(b))
	binary.BigEndian.PutUint16(frame, uint16(len(b)))
	copy(frame[2:], b)
	p.wmu.Lock()
	defer p.wmu.Unlock()
	if _, err := p.conn.Write(frame); err != nil {
		p.Close() // часть кадра могла уйти — поток больше не разобрать
		return 0, err
	}
	return len(b), nil
}

func (p *olcPacketConn) Close() error {
	p.once.Do(func() { close(p.done); p.conn.Close() })
	return nil
}

func (p *olcPacketConn) LocalAddr() net.Addr { return p.conn.LocalAddr() }

func (p *olcPacketConn) SetReadDeadline(t time.Time) error {
	p.dmu.Lock()
	defer p.dmu.Unlock()
	p.deadline = t
	close(p.changed)
	p.changed = make(chan struct{})
	return nil
}

func (p *olcPacketConn) SetWriteDeadline(t time.Time) error { return p.conn.SetWriteDeadline(t) }

func (p *olcPacketConn) SetDeadline(t time.Time) error {
	_ = p.SetReadDeadline(t)
	return p.SetWriteDeadline(t)
}
