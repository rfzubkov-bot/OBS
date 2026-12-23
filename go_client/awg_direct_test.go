package main

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
)

// Настоящее рукопожатие AmneziaWG по loopback: датаграмма клиента доходит до
// «raw-порта» сервера внутри туннеля и ответ возвращается.
func TestAWGRoundTrip(t *testing.T) {
	srvKey, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	probe, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	port := probe.LocalAddr().(*net.UDPAddr).Port
	probe.Close()

	serverIP := netip.MustParseAddr("10.77.0.1")
	clientIP := netip.MustParseAddr("10.77.0.2")
	hp := make([]byte, 32)
	rand.Read(hp)
	field := fmt.Sprintf("awg=%x,%d,%s,%s,%x,20,30,24,16,56003", srvKey.PublicKey().Bytes(), port, clientIP, serverIP, hp)
	c, err := parseAWGOffer(field)
	if err != nil {
		t.Fatal(err)
	}

	st := newAWGTun(serverIP)
	srv := device.NewDevice(st, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	defer srv.Close()
	err = srv.IpcSet(fmt.Sprintf("private_key=%s\nlisten_port=%d\njc=4\njmin=40\njmax=70\ns1=20\ns2=30\ns3=24\ns4=16\n"+
		"h1=1\nh2=2\nh3=3\nh4=4\nheader_protection_key=%x\npublic_key=%x\nallowed_ip=%s/32\n",
		hex.EncodeToString(srvKey.Bytes()), port, hp, awgKey.PublicKey().Bytes(), clientIP))
	if err != nil {
		t.Fatal(err)
	}
	if err := srv.Up(); err != nil {
		t.Fatal(err)
	}
	st.ports[56003] = func(src netip.AddrPort, p []byte) {
		st.send(56003, src, append([]byte("pong:"), p...))
	}

	dev, ct, err := newAWGDevice(c, netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), uint16(port)))
	if err != nil {
		t.Fatal(err)
	}
	defer dev.Close()
	pc := ct.dial(netip.AddrPortFrom(serverIP, 56003))
	defer pc.Close()

	buf := make([]byte, 2048)
	for try := 0; try < 10; try++ {
		if _, err := pc.WriteTo([]byte("ping"), nil); err != nil {
			t.Fatal(err)
		}
		pc.SetReadDeadline(time.Now().Add(time.Second))
		if n, _, err := pc.ReadFrom(buf); err == nil {
			if string(buf[:n]) != "pong:ping" {
				t.Fatalf("ответ %q", buf[:n])
			}
			return
		}
	}
	t.Fatal("ответ по AmneziaWG не пришёл")
}

func TestAWGOfferRejectsGarbage(t *testing.T) {
	for _, s := range []string{"awg=", "awg=1,2,3,4,5,6,7,8,9,10", "что-то"} {
		if _, err := parseAWGOffer(s); err == nil {
			t.Fatalf("принято %q", s)
		}
	}
}

func TestAWGFlipWaitBounded(t *testing.T) {
	if awgFlipWait(0) != 15*time.Second || awgFlipWait(100) != 10*time.Minute {
		t.Fatal(awgFlipWait(0), awgFlipWait(100))
	}
}

func TestRTPProbe(t *testing.T) {
	awgOffer.Store(&awgConf{})
	directViaAWG.Store(true)
	defer func() { awgOffer.Store(nil); directViaAWG.Store(false) }()
	r := &directRoute{}
	t0 := time.Now()
	r.stepTransport(t0, 1)
	r.stepTransport(t0.Add(time.Hour), 1)
	if directViaAWG.Load() {
		t.Fatal("RTP не проверяется")
	}
	r.stepTransport(t0.Add(time.Hour+time.Second), 0)
	r.stepTransport(t0.Add(time.Hour+17*time.Second), 0)
	if !directViaAWG.Load() || r.flips != 0 || rtpProbeWait(r.rtpProbes) != 2*time.Hour {
		t.Fatal(directViaAWG.Load(), r.flips, r.rtpProbes)
	}
}
