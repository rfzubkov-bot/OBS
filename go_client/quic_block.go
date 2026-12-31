package main

import (
	"encoding/binary"
	"log"
	"os"
	"sync/atomic"
	"time"
)

// Перевод QUIC на TCP (2.2.7). QUIC (UDP 443: YouTube, Google, Instagram)
// идёт мимо разрыва TCP на сервере (tcp_split.go) — без серверного
// управления перегрузкой и терпимости к перемешиванию пакетов между relay.
// В rawtun клиент отвечает на такой пакет ICMP «порт недоступен»: браузер и
// приложения сразу (без ожидания таймаута) переходят на TCP. Включается
// переключателем «Ускорять видео» (OBS_BLOCK_QUIC=1 от приложения).

const quicLogEvery = 10 * time.Minute

type quicBlocker struct {
	on       bool
	rejected atomic.Uint64
	logged   atomic.Uint64 // сколько было на момент прошлой строки в журнале
	lastLog  atomic.Int64  // UnixNano
}

func quicBlockFromEnv() bool { return os.Getenv("OBS_BLOCK_QUIC") == "1" }

// isQUICPacket — исходящий UDP на порт 443 (IPv4 или IPv6 без доп. заголовков).
func isQUICPacket(pkt []byte) bool {
	if len(pkt) < 20 {
		return false
	}
	var l4 []byte
	switch pkt[0] >> 4 {
	case 4:
		ihl := int(pkt[0]&0x0f) * 4
		if ihl < 20 || len(pkt) < ihl+8 || pkt[9] != 17 {
			return false
		}
		if binary.BigEndian.Uint16(pkt[6:8])&0x1fff != 0 {
			return false
		}
		l4 = pkt[ihl:]
	case 6:
		if len(pkt) < 48 || pkt[6] != 17 {
			return false
		}
		l4 = pkt[40:]
	default:
		return false
	}
	// Только «длинный заголовок» QUIC (начало соединения, старшие биты 11).
	// STUN и RTP звонков (WhatsApp, Telegram) на порту 443 так не начинаются.
	return binary.BigEndian.Uint16(l4[2:4]) == 443 && len(l4) > 8 && l4[8]&0xc0 == 0xc0
}

func csumAdd(sum uint32, b []byte) uint32 {
	for i := 0; i+1 < len(b); i += 2 {
		sum += uint32(b[i])<<8 | uint32(b[i+1])
	}
	if len(b)%2 == 1 {
		sum += uint32(b[len(b)-1]) << 8
	}
	return sum
}

func csumFold(sum uint32) uint16 {
	for sum>>16 != 0 {
		sum = sum&0xffff + sum>>16
	}
	return ^uint16(sum)
}

// quicUnreachable строит ответ «порт недоступен» на пакет pkt (для записи в TUN).
func quicUnreachable(pkt []byte) []byte {
	switch pkt[0] >> 4 {
	case 4:
		ihl := int(pkt[0]&0x0f) * 4
		quote := pkt[:ihl+8]
		out := make([]byte, 20+8+len(quote))
		out[0] = 0x45
		binary.BigEndian.PutUint16(out[2:4], uint16(len(out)))
		out[8] = 64
		out[9] = 1 // ICMP
		copy(out[12:16], pkt[16:20])
		copy(out[16:20], pkt[12:16])
		binary.BigEndian.PutUint16(out[10:12], csumFold(csumAdd(0, out[:20])))
		icmp := out[20:]
		icmp[0], icmp[1] = 3, 3 // destination unreachable / port unreachable
		copy(icmp[8:], quote)
		binary.BigEndian.PutUint16(icmp[2:4], csumFold(csumAdd(0, icmp)))
		return out
	case 6:
		quote := pkt
		if len(quote) > 1280-48 {
			quote = quote[:1280-48]
		}
		out := make([]byte, 40+8+len(quote))
		out[0] = 0x60
		plen := 8 + len(quote)
		binary.BigEndian.PutUint16(out[4:6], uint16(plen))
		out[6] = 58 // ICMPv6
		out[7] = 64
		copy(out[8:24], pkt[24:40])
		copy(out[24:40], pkt[8:24])
		icmp := out[40:]
		icmp[0], icmp[1] = 1, 4 // destination unreachable / port unreachable
		copy(icmp[8:], quote)
		var sum uint32
		sum = csumAdd(sum, out[8:40])
		sum += uint32(plen) + 58
		sum = csumAdd(sum, icmp)
		binary.BigEndian.PutUint16(icmp[2:4], csumFold(sum))
		return out
	}
	return nil
}

// rejectQUIC отвечает отказом в TUN через ReturnCh; true — пакет обработан.
func (d *Dispatcher) rejectQUIC(pkt []byte, now time.Time) bool {
	if !d.quic.on || d.tunFile == nil || !isQUICPacket(pkt) {
		return false
	}
	n := d.quic.rejected.Add(1)
	if reply := quicUnreachable(pkt); reply != nil {
		b := getPktBuf(len(reply))
		copy(b, reply)
		select {
		case d.ReturnCh <- b:
		default:
			putPktBuf(b)
		}
	}
	if n == 1 {
		d.quic.lastLog.Store(now.UnixNano())
		log.Printf("[QUIC] Ускорение видео: QUIC (UDP 443) отклоняется, приложения переходят на TCP")
	} else if last := d.quic.lastLog.Load(); now.UnixNano()-last >= int64(quicLogEvery) && d.quic.lastLog.CompareAndSwap(last, now.UnixNano()) {
		prev := d.quic.logged.Swap(n)
		log.Printf("[QUIC] За %d мин отклонено QUIC-пакетов: %d (всего %d)", int(quicLogEvery/time.Minute), n-prev, n)
	}
	return true
}
