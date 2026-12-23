package main

// AmneziaWG как вторая оболочка прямого пути (2.2.28, план п. 18).
// Порядок: прямой RTP → прямой AmneziaWG → VK. Внутри AmneziaWG идут те же
// пакеты raw-протокола (AUTH, keepalive, IP), поэтому роутер и авторизация
// сервера не меняются: AmneziaWG только переносит UDP-датаграммы до raw-порта
// по внутреннему адресу. Настройки сервер отдаёт в RAWCONF тому клиенту,
// который прислал свой публичный ключ (awg=); профили и пароли не меняются.

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"github.com/cbeuw/connutil"
)

const awgTunMTU = 1420

// awgKey — ключ этого запуска: приватная часть не покидает телефон.
var awgKey = func() *ecdh.PrivateKey {
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		panic(err)
	}
	return k
}()

func awgHelloField() string {
	return "|awg=" + base64.RawURLEncoding.EncodeToString(awgKey.PublicKey().Bytes())
}

// awgConf — предложение сервера: всё, что нужно для своей стороны туннеля.
type awgConf struct {
	serverPub, hpKey   string // hex
	port               int
	clientIP, serverIP netip.Addr
	s1, s2, s3, s4     int
	rawPort            int // внутренний порт raw на сервере
}

// parseAWGOffer разбирает поле "awg=pub,port,clientIP,serverIP,hpKey,s1,s2,s3,s4,rawPort".
func parseAWGOffer(field string) (awgConf, error) {
	var c awgConf
	f := strings.Split(strings.TrimPrefix(strings.TrimSpace(field), "awg="), ",")
	if len(f) != 10 {
		return c, fmt.Errorf("полей %d вместо 10", len(f))
	}
	var err error
	num := func(s string, max int) int {
		v, e := strconv.Atoi(s)
		if e != nil || v < 0 || v > max {
			err = fmt.Errorf("неверное число %q", s)
		}
		return v
	}
	for _, k := range []string{f[0], f[4]} {
		if b, e := hex.DecodeString(k); e != nil || len(b) != 32 {
			return c, fmt.Errorf("неверный ключ")
		}
	}
	c.serverPub, c.hpKey = f[0], f[4]
	c.port = num(f[1], 65535)
	c.s1, c.s2, c.s3, c.s4 = num(f[5], 1200), num(f[6], 1200), num(f[7], 1200), num(f[8], 1200)
	c.rawPort = num(f[9], 65535)
	if err != nil {
		return c, err
	}
	if c.clientIP, err = netip.ParseAddr(f[2]); err != nil || !c.clientIP.Is4() {
		return c, fmt.Errorf("неверный адрес клиента")
	}
	if c.serverIP, err = netip.ParseAddr(f[3]); err != nil || !c.serverIP.Is4() {
		return c, fmt.Errorf("неверный адрес сервера")
	}
	return c, nil
}

var (
	awgOffer atomic.Pointer[awgConf]
	// directViaAWG — прямые потоки сейчас идут через AmneziaWG, а не голым RTP.
	directViaAWG atomic.Bool

	awgMu      sync.Mutex
	awgDev     *device.Device
	awgTunnel  *awgTun
	awgDevConf awgConf
)

func setAWGOffer(field string) {
	c, err := parseAWGOffer(field)
	if err != nil {
		log.Printf("[МАРШРУТ] Настройки AmneziaWG от сервера не разобраны: %v", err)
		return
	}
	if old := awgOffer.Swap(&c); old == nil {
		log.Printf("[МАРШРУТ] Сервер предлагает запасной прямой путь через AmneziaWG")
	}
}

// awgTun — «TUN» внутри процесса: на выходе IPv4/UDP-пакеты для amneziawg,
// на входе они разбираются обратно в датаграммы нужного внутреннего порта.
type awgTun struct {
	local    netip.Addr
	out      chan []byte
	events   chan tun.Event
	closed   chan struct{}
	once     sync.Once
	mu       sync.Mutex
	ports    map[uint16]func(src netip.AddrPort, payload []byte)
	nextPort uint16
}

func newAWGTun(local netip.Addr) *awgTun {
	t := &awgTun{
		local:    local,
		out:      make(chan []byte, 512),
		events:   make(chan tun.Event, 1),
		closed:   make(chan struct{}),
		ports:    map[uint16]func(netip.AddrPort, []byte){},
		nextPort: 20000,
	}
	t.events <- tun.EventUp
	return t
}

func (t *awgTun) File() *os.File           { return nil }
func (t *awgTun) MTU() (int, error)        { return awgTunMTU, nil }
func (t *awgTun) Name() (string, error)    { return "awg-direct", nil }
func (t *awgTun) Events() <-chan tun.Event { return t.events }
func (t *awgTun) BatchSize() int           { return 1 }
func (t *awgTun) Close() error {
	t.once.Do(func() { close(t.closed); close(t.events) })
	return nil
}

func (t *awgTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	select {
	case p := <-t.out:
		sizes[0] = copy(bufs[0][offset:], p)
		return 1, nil
	case <-t.closed:
		return 0, os.ErrClosed
	}
}

func (t *awgTun) Write(bufs [][]byte, offset int) (int, error) {
	for _, b := range bufs {
		p := b[offset:]
		if len(p) < 28 || p[0]>>4 != 4 || p[9] != 17 {
			continue
		}
		ihl := int(p[0]&0x0f) * 4
		if ihl < 20 || len(p) < ihl+8 {
			continue
		}
		end := int(binary.BigEndian.Uint16(p[ihl+4:])) + ihl
		if end < ihl+8 || end > len(p) {
			continue
		}
		src := netip.AddrPortFrom(netip.AddrFrom4([4]byte(p[12:16])), binary.BigEndian.Uint16(p[ihl:]))
		t.mu.Lock()
		deliver := t.ports[binary.BigEndian.Uint16(p[ihl+2:])]
		t.mu.Unlock()
		if deliver != nil {
			deliver(src, p[ihl+8:end])
		}
	}
	return len(bufs), nil
}

// send кладёт UDP-датаграмму в туннель; очередь полна — теряется, как в сети.
func (t *awgTun) send(sport uint16, dst netip.AddrPort, payload []byte) {
	p := make([]byte, 28+len(payload))
	p[0], p[8], p[9] = 0x45, 64, 17
	binary.BigEndian.PutUint16(p[2:], uint16(len(p)))
	src4, dst4 := t.local.As4(), dst.Addr().As4()
	copy(p[12:], src4[:])
	copy(p[16:], dst4[:])
	var sum uint32
	for i := 0; i < 20; i += 2 {
		sum += uint32(binary.BigEndian.Uint16(p[i:]))
	}
	for sum > 0xffff {
		sum = sum&0xffff + sum>>16
	}
	binary.BigEndian.PutUint16(p[10:], ^uint16(sum))
	binary.BigEndian.PutUint16(p[20:], sport)
	binary.BigEndian.PutUint16(p[22:], dst.Port())
	binary.BigEndian.PutUint16(p[24:], uint16(8+len(payload)))
	// Контрольная сумма UDP в IPv4 необязательна (0); целостность даёт AmneziaWG.
	copy(p[28:], payload)
	select {
	case t.out <- p:
	default:
	}
}

// awgPacketConn — net.PacketConn поверх туннеля: всё пишется на один адрес.
type awgPacketConn struct {
	net.PacketConn // сторона сессии: чтение, дедлайны, адреса
	inner          net.PacketConn
	t              *awgTun
	port           uint16
	dst            netip.AddrPort
}

func (c *awgPacketConn) WriteTo(b []byte, _ net.Addr) (int, error) {
	c.t.send(c.port, c.dst, b)
	return len(b), nil
}

func (c *awgPacketConn) Close() error {
	c.t.mu.Lock()
	delete(c.t.ports, c.port)
	c.t.mu.Unlock()
	c.inner.Close()
	return c.PacketConn.Close()
}

func (t *awgTun) dial(dst netip.AddrPort) net.PacketConn {
	a, b := connutil.AsyncPacketPipe()
	t.mu.Lock()
	t.nextPort++
	port := t.nextPort
	t.ports[port] = func(_ netip.AddrPort, payload []byte) {
		_, _ = b.WriteTo(append([]byte(nil), payload...), a.LocalAddr())
	}
	t.mu.Unlock()
	return &awgPacketConn{PacketConn: a, inner: b, t: t, port: port, dst: dst}
}

// newAWGDevice поднимает клиентскую сторону туннеля до server (host:port).
func newAWGDevice(c awgConf, server netip.AddrPort) (*device.Device, *awgTun, error) {
	t := newAWGTun(c.clientIP)
	dev := device.NewDevice(t, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	err := dev.IpcSet(fmt.Sprintf("private_key=%s\njc=4\njmin=40\njmax=70\ns1=%d\ns2=%d\ns3=%d\ns4=%d\n"+
		"h1=1\nh2=2\nh3=3\nh4=4\nheader_protection_key=%s\n"+
		"public_key=%s\nendpoint=%s\nallowed_ip=%s/32\n",
		hex.EncodeToString(awgKey.Bytes()), c.s1, c.s2, c.s3, c.s4, c.hpKey, c.serverPub, server, c.serverIP))
	if err == nil {
		err = dev.Up()
	}
	if err != nil {
		dev.Close()
		return nil, nil, fmt.Errorf("AmneziaWG: %w", err)
	}
	return dev, t, nil
}

// dialAWG — прямой «сокет» до raw-порта сервера внутри AmneziaWG. Само UDP
// amneziawg идёт мимо VPN: приложение исключено из туннеля.
func dialAWG(peer *net.UDPAddr) (net.PacketConn, error) {
	c := awgOffer.Load()
	if c == nil {
		return nil, fmt.Errorf("AmneziaWG: сервер не предлагал")
	}
	ip, ok := netip.AddrFromSlice(peer.IP)
	if !ok {
		return nil, fmt.Errorf("AmneziaWG: неверный адрес сервера")
	}
	awgMu.Lock()
	defer awgMu.Unlock()
	if awgDev == nil || awgDevConf != *c {
		if awgDev != nil {
			awgDev.Close()
			awgDev = nil
		}
		dev, t, err := newAWGDevice(*c, netip.AddrPortFrom(ip.Unmap(), uint16(c.port)))
		if err != nil {
			return nil, err
		}
		awgDev, awgTunnel, awgDevConf = dev, t, *c
	}
	return awgTunnel.dial(netip.AddrPortFrom(c.serverIP, uint16(c.rawPort))), nil
}

// awgFlipWait — сколько прямые потоки должны молчать до смены оболочки:
// 15 с, дальше вдвое дольше, не больше 10 минут (батарея).
func awgFlipWait(flips int) time.Duration {
	return min(15*time.Second<<min(flips, 6), 10*time.Minute)
}

// waitTransportFlip отменяет сессию прямого потока, когда сменилась оболочка.
func waitTransportFlip(ctx context.Context, was bool) bool {
	return ctx.Err() == nil && directViaAWG.Load() != was
}
