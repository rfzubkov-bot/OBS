package main

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"testing"
	"time"
)

func TestOlcPacketConn(t *testing.T) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	go func() { // фальшивый SOCKS5 и эхо кадров за ним
		c, err := l.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		io.ReadFull(c, make([]byte, 3))
		c.Write([]byte{5, 0})
		io.ReadFull(c, make([]byte, 10))
		c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
		io.ReadFull(c, make([]byte, 2)) // порт
		io.Copy(c, c)
	}()

	olcSocks, olcBridge = l.Addr().String(), 56010
	defer func() { olcSocks = "" }()
	peer := &net.UDPAddr{IP: net.IPv4(1, 2, 3, 4), Port: 56002}
	p, err := dialOlc(context.Background(), peer)
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()

	buf := make([]byte, 2000)
	p.SetReadDeadline(time.Now().Add(50 * time.Millisecond))
	if _, _, err := p.ReadFrom(buf); !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("дедлайн: %v", err)
	}
	var ne net.Error
	if _, _, err := p.ReadFrom(buf); !errors.As(err, &ne) || !ne.Timeout() {
		t.Fatalf("не таймаут: %v", err)
	}
	p.SetReadDeadline(time.Now().Add(3 * time.Second))
	for _, size := range []int{1, 1400} {
		if _, err := p.WriteTo(make([]byte, size), peer); err != nil {
			t.Fatal(err)
		}
		n, from, err := p.ReadFrom(buf)
		if err != nil || n != size || from.String() != peer.String() {
			t.Fatalf("эхо %d: %d %v %v", size, n, from, err)
		}
	}
	p.Close()
	if _, _, err := p.ReadFrom(buf); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("после Close: %v", err)
	}
}
