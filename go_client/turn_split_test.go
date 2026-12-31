package main

import (
	"bytes"
	"net"
	"testing"
)

type recordConn struct {
	net.Conn
	parts [][]byte
}

func (c *recordConn) Write(p []byte) (int, error) {
	c.parts = append(c.parts, append([]byte(nil), p...))
	return len(p), nil
}

func TestTurnSplit(t *testing.T) {
	msg := make([]byte, 28)
	copy(msg, []byte{0x00, 0x03, 0x00, 0x08, 0x21, 0x12, 0xA4, 0x42})
	rec := &recordConn{}
	c := &splitConn{Conn: rec, left: turnSplitRequests}
	for i := 0; i < 3; i++ {
		if n, err := c.Write(msg); n != len(msg) || err != nil {
			t.Fatal(n, err)
		}
	}
	// Два запроса раздроблены на 4 части, третий ушёл целиком.
	if len(rec.parts) != 9 || len(rec.parts[0]) != 1 || len(rec.parts[1]) != 5 || len(rec.parts[2]) != 2 || len(rec.parts[8]) != len(msg) {
		t.Fatalf("части: %d", len(rec.parts))
	}
	if !bytes.Equal(bytes.Join(rec.parts[:4], nil), msg) {
		t.Fatal("байты изменились")
	}
	data := &recordConn{}
	d := &splitConn{Conn: data, left: turnSplitRequests}
	d.Write([]byte{0x40, 0x00, 0x00, 0x01, 1, 2, 3, 4})
	d.Write(msg)
	if len(data.parts) != 2 {
		t.Fatal("после других данных дробления нет")
	}
}
