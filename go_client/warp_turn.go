package main

// Опыт 2.2.67: WARP через relay VK Teams, без своего сервера.
//
// Раньше рукопожатие WARP через VK проходило, а данные нет. Гипотеза: VK режет
// крупные пакеты (рукопожатие — 92–148 байт, данные — до 1280 плюс заголовки TURN).
// Проверка «-warp-turn-probe» поднимает WireGuard WARP поверх TURN-relay VK Teams
// (UDP и TCP до TURN) и пингует внутри туннеля пакетами разного размера. Итог —
// строки «WARP_TURN ...» для журнала приложения. Подключения через это пока нет.

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"log"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/pion/transport/v5/stdnet"
	"github.com/pion/turn/v5"
)

// Размеры IP-пакета пинга внутри туннеля: малый, средние и почти MTU WARP (1280).
var warpTurnSizes = []int{28, 600, 1000, 1240}

// turnBind — conn.Bind поверх TURN-relay: пакеты WireGuard уходят через relay VK.
// Close от устройства не закрывает relay: устройство при Up делает Close+Open.
// Relay закрывает владелец (shutdown).
type turnBind struct {
	pc   net.PacketConn
	once sync.Once
}

type turnEndpoint struct{ ap netip.AddrPort }

func (e *turnEndpoint) ClearSrc()           {}
func (e *turnEndpoint) SrcToString() string { return "" }
func (e *turnEndpoint) DstToString() string { return e.ap.String() }
func (e *turnEndpoint) DstToBytes() []byte  { b, _ := e.ap.MarshalBinary(); return b }
func (e *turnEndpoint) DstIP() netip.Addr   { return e.ap.Addr() }
func (e *turnEndpoint) SrcIP() netip.Addr   { return netip.Addr{} }

func (b *turnBind) Open(uint16) ([]conn.ReceiveFunc, uint16, error) {
	recv := func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		n, addr, err := b.pc.ReadFrom(packets[0])
		if err != nil {
			return 0, net.ErrClosed
		}
		ua, ok := addr.(*net.UDPAddr)
		if !ok {
			return 0, nil
		}
		ap := ua.AddrPort()
		sizes[0], eps[0] = n, &turnEndpoint{netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())}
		return 1, nil
	}
	return []conn.ReceiveFunc{recv}, 0, nil
}

func (b *turnBind) Close() error         { return nil }
func (b *turnBind) SetMark(uint32) error { return nil }
func (b *turnBind) BatchSize() int       { return 1 }
func (b *turnBind) shutdown()            { b.once.Do(func() { _ = b.pc.Close() }) }
func (b *turnBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	ap, err := netip.ParseAddrPort(s)
	if err != nil {
		return nil, err
	}
	return &turnEndpoint{ap}, nil
}

func (b *turnBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	e, ok := ep.(*turnEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	to := net.UDPAddrFromAddrPort(e.ap)
	for _, buf := range bufs {
		if _, err := b.pc.WriteTo(buf, to); err != nil {
			return err
		}
	}
	return nil
}

// sizedEchoPacket — ICMP echo заданной длины всего IP-пакета (не меньше 28).
func sizedEchoPacket(src, dst netip.Addr, seq uint16, size int) []byte {
	p := echoPacket(src, dst, seq)
	if size <= len(p) {
		return p
	}
	p = append(p, make([]byte, size-len(p))...)
	binary.BigEndian.PutUint16(p[2:], uint16(len(p)))
	p[10], p[11] = 0, 0
	binary.BigEndian.PutUint16(p[10:], inetSum(p[:20]))
	p[22], p[23] = 0, 0
	binary.BigEndian.PutUint16(p[22:], inetSum(p[20:]))
	return p
}

// pingSized шлёт пинг нужного размера и ждёт ответ до wait; 0 — ответа нет.
func (t *warpTun) pingSized(size int, wait time.Duration) int64 {
	seq := uint16(t.echoSeq.Add(1))
	since := time.Now().UnixNano()
	t.echoSent.Store(since)
	select {
	case t.in <- sizedEchoPacket(t.ip, warpEchoTo, seq, size):
	default:
		return 0
	}
	for end := time.Now().Add(wait); time.Now().Before(end); {
		if t.pongAt.Load() > since {
			return t.rttMs.Load()
		}
		time.Sleep(10 * time.Millisecond)
	}
	return 0
}

func warpHandshakeDone(dev *device.Device) bool {
	var b strings.Builder
	if dev.IpcGetOperation(&b) != nil {
		return false
	}
	for _, line := range strings.Split(b.String(), "\n") {
		if v, ok := strings.CutPrefix(line, "last_handshake_time_sec="); ok && v != "0" {
			return true
		}
	}
	return false
}

// openTeamsRelay — TURN-relay VK Teams нужным транспортом (udp/tcp).
func openTeamsRelay(ctx context.Context, creds TurnCredentials, transport string) (net.PacketConn, func(), error) {
	target, err := selectTurnTarget(&TurnParams{Transport: transport}, creds.ServerAddrs, 0)
	if err != nil {
		return nil, nil, err
	}
	dctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	c, closer, err := dialTURNConn(dctx, target)
	if err != nil {
		return nil, nil, err
	}
	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         target.Addr,
		TURNServerAddr:         target.Addr,
		Conn:                   c,
		Net:                    new(stdnet.Net),
		Username:               creds.Username,
		Password:               creds.Password,
		RequestedAddressFamily: turn.RequestedAddressFamilyIPv4,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		closer.Close()
		return nil, nil, err
	}
	cleanup := func() { tc.Close(); closer.Close() }
	if err := tc.Listen(); err != nil {
		cleanup()
		return nil, nil, err
	}
	type res struct {
		pc  net.PacketConn
		err error
	}
	ch := make(chan res, 1)
	go func() { pc, err := tc.Allocate(); ch <- res{pc, err} }()
	select {
	case r := <-ch:
		if r.err != nil {
			cleanup()
			return nil, nil, r.err
		}
		return r.pc, cleanup, nil
	case <-time.After(10 * time.Second):
		cleanup()
		return nil, nil, errors.New("TURN Allocate: таймаут")
	case <-ctx.Done():
		cleanup()
		return nil, nil, ctx.Err()
	}
}

// warpTurnTry — одна попытка: WARP поверх relay; строка итога без ключей и адресов.
func warpTurnTry(ctx context.Context, c warpConf, creds TurnCredentials, transport string) string {
	head := "WARP_TURN " + strings.ToUpper(transport) + ": "
	relay, cleanup, err := openTeamsRelay(ctx, creds, transport)
	if err != nil {
		return head + "relay VK не выдан — " + errhintShort(err)
	}
	defer cleanup()
	bind := &turnBind{pc: relay}
	defer bind.shutdown()
	t := newWarpTun(warpIdle{make(chan struct{})}, c.ip)
	dev := device.NewDevice(t, bind, device.NewLogger(device.LogLevelSilent, ""))
	defer dev.Close()
	if err := dev.IpcSet(c.uapi()); err != nil {
		return head + "настройки WARP не приняты"
	}
	if err := dev.Up(); err != nil {
		return head + "устройство не поднялось"
	}
	// Два адреса, не все двенадцать: через relay каждый — новое разрешение TURN.
	eps := c.endpoints()
	if len(eps) > 2 {
		eps = eps[:2]
	}
	shook := false
	for i, ep := range eps {
		if i > 0 {
			_ = dev.IpcSet(fmt.Sprintf("public_key=%s\nupdate_only=true\nendpoint=%s\n", c.pubHex, ep))
		}
		for end := time.Now().Add(warpEndpointWait); time.Now().Before(end) && !shook; {
			t.ping()
			select {
			case <-ctx.Done():
				return head + "прервано"
			case <-time.After(time.Second):
			}
			shook = warpHandshakeDone(dev)
		}
		if shook {
			break
		}
	}
	if !shook {
		return head + "рукопожатия нет (relay выдан, WARP не ответил)"
	}
	parts := make([]string, 0, len(warpTurnSizes))
	for _, size := range warpTurnSizes {
		best := int64(0)
		for try := 0; try < 2 && best == 0; try++ {
			best = t.pingSized(size, 2*time.Second)
		}
		if best > 0 {
			parts = append(parts, fmt.Sprintf("%d Б: %d мс", size, best))
		} else {
			parts = append(parts, fmt.Sprintf("%d Б: нет", size))
		}
	}
	st := warpDeviceStats(dev)
	return head + "рукопожатие есть; пинг внутри — " + strings.Join(parts, ", ") +
		fmt.Sprintf(" (↓%d ↑%d Б)", st.rx, st.tx)
}

// errhintShort — ошибка одной строкой, без адресов.
func errhintShort(err error) string {
	s := errAddr.ReplaceAllString(err.Error(), "<ip>")
	if len(s) > 120 {
		s = s[:120]
	}
	return s
}

// warpTurnProbe печатает итог опыта по UDP и TCP до TURN.
func warpTurnProbe(ctx context.Context, link string) {
	c, err := parseWarpLink(link)
	if err != nil {
		fmt.Println("WARP_TURN ошибка профиля")
		return
	}
	creds, err := fetchTeamsCredentials(ctx, "", 0)
	if err != nil {
		fmt.Println("WARP_TURN VK Teams не дал relay — " + errhintShort(err))
		return
	}
	for _, tr := range []string{turnTransportUDP, turnTransportTCP} {
		line := warpTurnTry(ctx, c, creds, tr)
		log.Print(line)
		fmt.Println(line)
	}
}
