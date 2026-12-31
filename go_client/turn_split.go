package main

import (
	"encoding/binary"
	"net"
	"sync/atomic"
	"time"
)

// Дробление первого запроса к TURN по TCP (3.0.8, экспериментально, ключ -turn-split).
// Заголовок запроса Allocate уходит четырьмя частями с паузами: фильтр оператора,
// который смотрит только на первый кусок, не узнаёт в нём TURN. Байты не меняются.

var turnSplitEnabled bool

// turnSplitCount — сколько запросов раздроблено в этом запуске, для строки [СТАТИСТИКА].
var turnSplitCount atomic.Int64

const (
	// Два запроса: первый и повтор после ответа 401.
	turnSplitRequests = 2
	turnSplitPause    = 5 * time.Millisecond
)

// splitConn дробит первые запросы Allocate, остальное пишет как есть.
type splitConn struct {
	net.Conn
	left int
}

func isAllocateRequest(p []byte) bool {
	return len(p) >= 20 && len(p)%4 == 0 &&
		binary.BigEndian.Uint16(p[0:2]) == 0x0003 &&
		int(binary.BigEndian.Uint16(p[2:4])) == len(p)-20 &&
		binary.BigEndian.Uint32(p[4:8]) == 0x2112A442
}

// Write вызывается библиотекой TURN одним куском на сообщение.
func (c *splitConn) Write(p []byte) (int, error) {
	if c.left == 0 || !isAllocateRequest(p) {
		c.left = 0
		return c.Conn.Write(p)
	}
	c.left--
	turnSplitCount.Add(1)
	sent := 0
	for _, end := range []int{1, 6, 8, len(p)} {
		n, err := c.Conn.Write(p[sent:end])
		sent += n
		if err != nil {
			return sent, err
		}
		if end < len(p) {
			time.Sleep(turnSplitPause)
		}
	}
	return sent, nil
}
