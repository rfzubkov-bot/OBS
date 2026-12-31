package main

import (
	"encoding/binary"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func quicTestV4(dport uint16) []byte {
	p := make([]byte, 20+8+30)
	p[0] = 0x45
	binary.BigEndian.PutUint16(p[2:4], uint16(len(p)))
	p[8] = 64
	p[9] = 17
	copy(p[12:16], []byte{10, 0, 0, 2})
	copy(p[16:20], []byte{142, 250, 1, 1})
	binary.BigEndian.PutUint16(p[20:22], 50000)
	binary.BigEndian.PutUint16(p[22:24], dport)
	p[28] = 0xc3
	return p
}

func quicTestV6(dport uint16) []byte {
	p := make([]byte, 40+8+1300)
	p[0] = 0x60
	p[6] = 17
	p[7] = 64
	p[8], p[23] = 0xfd, 2
	p[24], p[39] = 0x2a, 1
	binary.BigEndian.PutUint16(p[42:44], dport)
	p[48] = 0xc3
	return p
}

func TestIsQUICPacket(t *testing.T) {
	if !isQUICPacket(quicTestV4(443)) || !isQUICPacket(quicTestV6(443)) {
		t.Fatal("UDP 443 не распознан")
	}
	if isQUICPacket(quicTestV4(53)) || isQUICPacket(quicTestV6(4433)) {
		t.Fatal("другой порт принят за QUIC")
	}
	stun, rtp := quicTestV4(443), quicTestV4(443)
	stun[28], rtp[28] = 0x00, 0x80
	if isQUICPacket(stun) || isQUICPacket(rtp) {
		t.Fatal("STUN или RTP звонка принят за QUIC")
	}
	tcp := quicTestV4(443)
	tcp[9] = 6
	if isQUICPacket(tcp) {
		t.Fatal("TCP 443 принят за QUIC")
	}
	frag := quicTestV4(443)
	frag[7] = 10
	if isQUICPacket(frag) {
		t.Fatal("не первый фрагмент принят за QUIC")
	}
}

func TestQUICUnreachableV4(t *testing.T) {
	in := quicTestV4(443)
	out := quicUnreachable(in)
	if out[9] != 1 || out[20] != 3 || out[21] != 3 {
		t.Fatalf("не ICMP port unreachable: proto=%d type=%d code=%d", out[9], out[20], out[21])
	}
	if string(out[12:16]) != string(in[16:20]) || string(out[16:20]) != string(in[12:16]) {
		t.Fatal("адреса не поменяны местами")
	}
	if csumFold(csumAdd(0, out[:20])) != 0 || csumFold(csumAdd(0, out[20:])) != 0 {
		t.Fatal("неверная контрольная сумма")
	}
	if string(out[28:]) != string(in[:28]) {
		t.Fatal("в ICMP нет заголовка исходного пакета")
	}
}

func TestQUICUnreachableV6(t *testing.T) {
	in := quicTestV6(443)
	out := quicUnreachable(in)
	if len(out) > 1280 || out[6] != 58 || out[40] != 1 || out[41] != 4 {
		t.Fatalf("не ICMPv6 port unreachable: len=%d nh=%d type=%d code=%d", len(out), out[6], out[40], out[41])
	}
	plen := int(binary.BigEndian.Uint16(out[4:6]))
	if plen != len(out)-40 {
		t.Fatal("неверная длина")
	}
	sum := csumAdd(0, out[8:40])
	sum += uint32(plen) + 58
	if csumFold(csumAdd(sum, out[40:])) != 0 {
		t.Fatal("неверная контрольная сумма ICMPv6")
	}
}

func TestRejectQUICOnlyWhenOn(t *testing.T) {
	d := &Dispatcher{ReturnCh: make(chan []byte, 4), tunFile: tunFileForTest(t)}
	if d.rejectQUIC(quicTestV4(443), time.Now()) {
		t.Fatal("отклонено при выключенном переключателе")
	}
	d.quic.on = true
	if d.rejectQUIC(quicTestV4(80), time.Now()) {
		t.Fatal("отклонён не QUIC")
	}
	if !d.rejectQUIC(quicTestV4(443), time.Now()) {
		t.Fatal("QUIC не отклонён")
	}
	select {
	case r := <-d.ReturnCh:
		if r[9] != 1 {
			t.Fatal("в TUN ушёл не ICMP")
		}
	default:
		t.Fatal("ответ не отправлен в TUN")
	}
	if d.quic.rejected.Load() != 1 {
		t.Fatal("счётчик не вырос")
	}
}

// tunFileForTest — любой открытый файл: rejectQUIC проверяет только, что режим rawtun.
func tunFileForTest(t *testing.T) *os.File {
	f, err := os.Create(filepath.Join(t.TempDir(), "tun"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { f.Close() })
	return f
}
