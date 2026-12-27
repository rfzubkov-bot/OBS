package main

// TUN для WARP: пакеты телефона плюс свои ICMP-проверки внутри туннеля. Клиент исключён
// из VPN и обычным сокетом в туннель не попадает, а одного рукопожатия мало: оператор
// может пропустить его и отбрасывать данные.

import (
	"encoding/binary"
	"io"
	"net/netip"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
)

const (
	warpBatch  = 32
	warpEchoID = 0x4f42
)

var warpEchoTo = netip.MustParseAddr("1.1.1.1")

type warpTun struct {
	rw     io.ReadWriteCloser
	ip     netip.Addr
	in     chan []byte // пакеты телефона и проверки, на отправку в туннель
	free   chan []byte
	events chan tun.Event
	done   chan struct{}
	once   sync.Once

	echoSeq  atomic.Uint32
	echoSent atomic.Int64 // время последней проверки, UnixNano
	pongAt   atomic.Int64
	rttMs    atomic.Int64
}

func newWarpTun(rw io.ReadWriteCloser, ip netip.Addr) *warpTun {
	t := &warpTun{
		rw: rw, ip: ip,
		in:     make(chan []byte, 256),
		free:   make(chan []byte, 256),
		events: make(chan tun.Event, 1),
		done:   make(chan struct{}),
	}
	t.events <- tun.EventUp
	go t.readLoop()
	return t
}

func (t *warpTun) readLoop() {
	for {
		var b []byte
		select {
		case b = <-t.free:
			b = b[:cap(b)]
		default:
			b = make([]byte, 2048)
		}
		n, err := t.rw.Read(b)
		if err != nil {
			t.Close()
			return
		}
		if n == 0 {
			continue
		}
		select {
		case t.in <- b[:n]:
		case <-t.done:
			return
		}
	}
}

func (t *warpTun) File() *os.File           { return nil }
func (t *warpTun) MTU() (int, error)        { return warpMTU, nil }
func (t *warpTun) Name() (string, error)    { return "warp", nil }
func (t *warpTun) Events() <-chan tun.Event { return t.events }
func (t *warpTun) BatchSize() int           { return warpBatch }

func (t *warpTun) Close() error {
	t.once.Do(func() {
		close(t.done)
		close(t.events)
		t.rw.Close()
	})
	return nil
}

func (t *warpTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	var p []byte
	select {
	case p = <-t.in:
	case <-t.done:
		return 0, os.ErrClosed
	}
	n := 0
	for {
		sizes[n] = copy(bufs[n][offset:], p)
		n++
		select {
		case t.free <- p:
		default:
		}
		if n == len(bufs) {
			return n, nil
		}
		select {
		case p = <-t.in:
		default:
			return n, nil
		}
	}
}

func (t *warpTun) Write(bufs [][]byte, offset int) (int, error) {
	for i, b := range bufs {
		p := b[offset:]
		if t.takePong(p) {
			continue
		}
		if _, err := t.rw.Write(p); err != nil {
			return i, err
		}
	}
	return len(bufs), nil
}

// ping кладёт в туннель ICMP-запрос; ответ отмечает takePong.
func (t *warpTun) ping() {
	seq := uint16(t.echoSeq.Add(1))
	t.echoSent.Store(time.Now().UnixNano())
	select {
	case t.in <- echoPacket(t.ip, warpEchoTo, seq):
	default: // очередь полна — трафик идёт, проверка не нужна
	}
}

func (t *warpTun) takePong(p []byte) bool {
	if len(p) < 28 || p[0]>>4 != 4 || p[9] != 1 {
		return false
	}
	h := int(p[0]&15) * 4
	if len(p) < h+8 || p[h] != 0 || binary.BigEndian.Uint16(p[h+4:]) != warpEchoID ||
		[4]byte(p[12:16]) != warpEchoTo.As4() {
		return false
	}
	now := time.Now().UnixNano()
	if binary.BigEndian.Uint16(p[h+6:]) == uint16(t.echoSeq.Load()) {
		t.rttMs.Store(max(1, (now-t.echoSent.Load())/int64(time.Millisecond)))
	}
	t.pongAt.Store(now)
	return true
}

func echoPacket(src, dst netip.Addr, seq uint16) []byte {
	p := make([]byte, 28, 2048)
	p[0], p[8], p[9] = 0x45, 64, 1
	binary.BigEndian.PutUint16(p[2:], uint16(len(p)))
	s, d := src.As4(), dst.As4()
	copy(p[12:], s[:])
	copy(p[16:], d[:])
	binary.BigEndian.PutUint16(p[10:], inetSum(p[:20]))
	p[20] = 8
	binary.BigEndian.PutUint16(p[24:], warpEchoID)
	binary.BigEndian.PutUint16(p[26:], seq)
	binary.BigEndian.PutUint16(p[22:], inetSum(p[20:]))
	return p
}

func inetSum(b []byte) uint16 {
	var s uint32
	for i := 0; i+1 < len(b); i += 2 {
		s += uint32(binary.BigEndian.Uint16(b[i:]))
	}
	for s>>16 != 0 {
		s = s&0xffff + s>>16
	}
	return ^uint16(s)
}
