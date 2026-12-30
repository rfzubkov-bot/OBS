package main

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"testing"
	"time"
)

func TestOlcBridge(t *testing.T) {
	udp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			n, a, err := udp.ReadFromUDP(buf)
			if err != nil {
				return
			}
			udp.WriteToUDP(buf[:n], a)
		}
	}()
	port := udp.LocalAddr().(*net.UDPAddr).Port

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if _, err := startOlcBridge(ctx, "0.0.0.0:0", []int{port}); err == nil {
		t.Fatal("мост открылся наружу")
	}
	addr, err := startOlcBridge(ctx, "127.0.0.1:0", []int{port})
	if err != nil {
		t.Fatal(err)
	}

	send := func(p int, payload []byte) ([]byte, error) {
		c, err := net.Dial("tcp", addr.String())
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(3 * time.Second))
		msg := binary.BigEndian.AppendUint16(nil, uint16(p))
		msg = binary.BigEndian.AppendUint16(msg, uint16(len(payload)))
		if _, err := c.Write(append(msg, payload...)); err != nil {
			return nil, err
		}
		out := make([]byte, 2+len(payload))
		_, err = io.ReadFull(c, out)
		return out, err
	}

	payload := make([]byte, 1400)
	payload[1399] = 7
	out, err := send(port, payload)
	if err != nil || int(binary.BigEndian.Uint16(out)) != 1400 || out[1401] != 7 {
		t.Fatalf("эхо: %v", err)
	}
	if _, err := send(port+1, payload); err == nil {
		t.Fatal("чужой порт пропущен")
	}
}
