package trafficstats

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"net/netip"

	"golang.org/x/crypto/hkdf"
	"golang.org/x/net/dns/dnsmessage"
)

// ── IP-пакет из NFLOG ──

// Packet — разобранный IPv4-пакет: адреса, протокол, порты и полезная нагрузка L4.
type Packet struct {
	Proto   uint8
	Src     netip.AddrPort
	Dst     netip.AddrPort
	Seq     uint32 // TCP
	Payload []byte
}

const (
	ProtoTCP = 6
	ProtoUDP = 17
)

// ParseIPv4 разбирает IPv4 + TCP/UDP. Фрагменты и прочие протоколы — ошибка.
func ParseIPv4(b []byte) (Packet, error) {
	var p Packet
	if len(b) < 20 || b[0]>>4 != 4 {
		return p, errors.New("не IPv4")
	}
	ihl := int(b[0]&0x0f) * 4
	total := int(binary.BigEndian.Uint16(b[2:4]))
	if ihl < 20 || len(b) < ihl {
		return p, errors.New("короткий заголовок")
	}
	if total > len(b) || total < ihl {
		total = len(b) // NFLOG мог обрезать пакет до snaplen
	}
	if frag := binary.BigEndian.Uint16(b[6:8]); frag&0x1fff != 0 {
		return p, errors.New("фрагмент")
	}
	src := netip.AddrFrom4([4]byte(b[12:16]))
	dst := netip.AddrFrom4([4]byte(b[16:20]))
	l4 := b[ihl:total]
	p.Proto = b[9]
	switch p.Proto {
	case ProtoTCP:
		if len(l4) < 20 {
			return p, errors.New("короткий TCP")
		}
		off := int(l4[12]>>4) * 4
		if off < 20 || off > len(l4) {
			return p, errors.New("кривой TCP")
		}
		p.Src = netip.AddrPortFrom(src, binary.BigEndian.Uint16(l4[0:2]))
		p.Dst = netip.AddrPortFrom(dst, binary.BigEndian.Uint16(l4[2:4]))
		p.Seq = binary.BigEndian.Uint32(l4[4:8])
		p.Payload = l4[off:]
	case ProtoUDP:
		if len(l4) < 8 {
			return p, errors.New("короткий UDP")
		}
		p.Src = netip.AddrPortFrom(src, binary.BigEndian.Uint16(l4[0:2]))
		p.Dst = netip.AddrPortFrom(dst, binary.BigEndian.Uint16(l4[2:4]))
		p.Payload = l4[8:]
	default:
		return p, errors.New("не TCP/UDP")
	}
	return p, nil
}

// ── DNS ──

// DNSAnswer — запрошенное имя и адреса из ответа (по цепочке CNAME).
type DNSAnswer struct {
	Name string
	IPs  []netip.Addr
	TTL  uint32
}

// ParseDNSResponse: имя из вопроса (его и вводил пользователь) и все A/AAAA ответа.
func ParseDNSResponse(b []byte) (DNSAnswer, error) {
	var out DNSAnswer
	var p dnsmessage.Parser
	h, err := p.Start(b)
	if err != nil {
		return out, err
	}
	if !h.Response || h.RCode != dnsmessage.RCodeSuccess {
		return out, errors.New("не ответ")
	}
	q, err := p.Question()
	if err != nil {
		return out, err
	}
	out.Name = NormalizeDomain(q.Name.String())
	if err := p.SkipAllQuestions(); err != nil {
		return out, err
	}
	for {
		ah, err := p.AnswerHeader()
		if err == dnsmessage.ErrSectionDone {
			break
		}
		if err != nil {
			return out, err
		}
		switch ah.Type {
		case dnsmessage.TypeA:
			r, err := p.AResource()
			if err != nil {
				return out, err
			}
			out.IPs = append(out.IPs, netip.AddrFrom4(r.A))
		case dnsmessage.TypeAAAA:
			r, err := p.AAAAResource()
			if err != nil {
				return out, err
			}
			out.IPs = append(out.IPs, netip.AddrFrom16(r.AAAA))
		default:
			if err := p.SkipAnswer(); err != nil {
				return out, err
			}
			continue
		}
		if out.TTL == 0 || ah.TTL < out.TTL {
			out.TTL = ah.TTL
		}
	}
	if out.Name == "" || len(out.IPs) == 0 {
		return out, errors.New("нет адресов")
	}
	return out, nil
}

// ── TLS ClientHello ──

// ErrNeedMore — данных пока не хватает (ClientHello продолжится в следующем пакете).
var ErrNeedMore = errors.New("нужно больше данных")

// TLSRecordsPayload склеивает тела записей TLS handshake из начала TCP-потока.
func TLSRecordsPayload(stream []byte) ([]byte, error) {
	var out []byte
	for len(stream) > 0 {
		if len(stream) < 5 {
			return out, ErrNeedMore
		}
		if stream[0] != 0x16 || stream[1] != 0x03 {
			if out == nil {
				return nil, errors.New("не TLS handshake")
			}
			return out, nil
		}
		n := int(binary.BigEndian.Uint16(stream[3:5]))
		if len(stream) < 5+n {
			return append(out, stream[5:]...), ErrNeedMore
		}
		out = append(out, stream[5:5+n]...)
		stream = stream[5+n:]
	}
	return out, nil
}

// ClientHelloSNI достаёт server_name из сообщения ClientHello (без записи TLS).
func ClientHelloSNI(hs []byte) (string, error) {
	if len(hs) < 4 {
		return "", ErrNeedMore
	}
	if hs[0] != 1 {
		return "", errors.New("не ClientHello")
	}
	n := int(hs[1])<<16 | int(hs[2])<<8 | int(hs[3])
	body := hs[4:]
	full := len(body) >= n
	if full {
		body = body[:n]
	}
	r := reader{b: body}
	r.skip(2 + 32) // версия, random
	r.skip(int(r.u8()))
	r.skip(int(r.u16()))
	r.skip(int(r.u8()))
	extLen := int(r.u16())
	if r.bad {
		return "", needOrBad(full)
	}
	ext := reader{b: r.rest()}
	if len(ext.b) > extLen {
		ext.b = ext.b[:extLen]
	}
	for len(ext.b) >= 4 {
		typ := ext.u16()
		l := int(ext.u16())
		data := ext.take(l)
		if ext.bad {
			return "", needOrBad(full)
		}
		if typ != 0 {
			continue
		}
		sr := reader{b: data}
		sr.u16() // длина списка
		for len(sr.b) >= 3 {
			kind := sr.u8()
			name := sr.take(int(sr.u16()))
			if sr.bad {
				break
			}
			if kind == 0 {
				return NormalizeDomain(string(name)), nil
			}
		}
		return "", errors.New("нет имени")
	}
	return "", needOrBad(full)
}

func needOrBad(full bool) error {
	if full {
		return errors.New("нет SNI")
	}
	return ErrNeedMore
}

type reader struct {
	b   []byte
	bad bool
}

func (r *reader) take(n int) []byte {
	if r.bad || n < 0 || n > len(r.b) {
		r.bad = true
		return nil
	}
	v := r.b[:n]
	r.b = r.b[n:]
	return v
}
func (r *reader) skip(n int) { r.take(n) }
func (r *reader) rest() []byte {
	if r.bad {
		return nil
	}
	return r.b
}
func (r *reader) u8() uint8 {
	b := r.take(1)
	if b == nil {
		return 0
	}
	return b[0]
}
func (r *reader) u16() uint16 {
	b := r.take(2)
	if b == nil {
		return 0
	}
	return binary.BigEndian.Uint16(b)
}

// ── QUIC Initial ──

const (
	quicV1 = 0x00000001
	quicV2 = 0x6b3343cf
)

var (
	quicSaltV1 = []byte{0x38, 0x76, 0x2c, 0xf7, 0xf5, 0x59, 0x34, 0xb3, 0x4d, 0x17, 0x9a, 0xe6, 0xa4, 0xc8, 0x0c, 0xad, 0xcc, 0xbb, 0x7f, 0x0a}
	quicSaltV2 = []byte{0x0d, 0xed, 0xe3, 0xde, 0xf7, 0x00, 0xa6, 0xdb, 0x81, 0x93, 0x81, 0xbe, 0x6e, 0x26, 0x9d, 0xcb, 0xf9, 0xbd, 0x2e, 0xd9}
)

func hkdfExpandLabel(secret []byte, label string, length int) []byte {
	full := "tls13 " + label
	info := make([]byte, 0, 4+len(full))
	info = append(info, byte(length>>8), byte(length), byte(len(full)))
	info = append(info, full...)
	info = append(info, 0)
	out := make([]byte, length)
	_, _ = hkdf.Expand(sha256.New, secret, info).Read(out)
	return out
}

// quicClientKeys — ключ, iv и ключ защиты заголовка Initial клиента (RFC 9001 / 9369).
func quicClientKeys(version uint32, dcid []byte) (key, iv, hp []byte) {
	salt, pfx := quicSaltV1, "quic "
	if version == quicV2 {
		salt, pfx = quicSaltV2, "quicv2 "
	}
	initial := hkdf.Extract(sha256.New, dcid, salt)
	client := hkdfExpandLabel(initial, "client in", 32)
	return hkdfExpandLabel(client, pfx+"key", 16), hkdfExpandLabel(client, pfx+"iv", 12), hkdfExpandLabel(client, pfx+"hp", 16)
}

func quicVarint(b []byte) (uint64, int) {
	if len(b) == 0 {
		return 0, 0
	}
	n := 1 << (b[0] >> 6)
	if len(b) < n {
		return 0, 0
	}
	v := uint64(b[0] & 0x3f)
	for i := 1; i < n; i++ {
		v = v<<8 | uint64(b[i])
	}
	return v, n
}

// CryptoFragment — кусок CRYPTO-фрейма Initial.
type CryptoFragment struct {
	Offset uint64
	Data   []byte
}

// QUICInitial расшифровывает первый Initial-пакет клиента в датаграмме и
// возвращает DCID и CRYPTO-фрагменты (ClientHello может идти в нескольких пакетах
// и не по порядку).
func QUICInitial(b []byte) (dcid []byte, frags []CryptoFragment, err error) {
	if len(b) < 7 || b[0]&0x80 == 0 {
		return nil, nil, errors.New("не длинный заголовок")
	}
	version := binary.BigEndian.Uint32(b[1:5])
	ptype := (b[0] >> 4) & 0x03
	switch {
	case version == quicV1 && ptype == 0, version == quicV2 && ptype == 1:
	default:
		return nil, nil, errors.New("не Initial")
	}
	pos := 5
	dl := int(b[pos])
	pos++
	if dl > 20 || pos+dl > len(b) {
		return nil, nil, errors.New("кривой DCID")
	}
	dcid = b[pos : pos+dl]
	pos += dl
	if pos >= len(b) {
		return nil, nil, errors.New("обрыв")
	}
	sl := int(b[pos])
	pos += 1 + sl
	tl, n := quicVarint(b[pos:])
	if n == 0 {
		return nil, nil, errors.New("обрыв")
	}
	pos += n + int(tl)
	length, n := quicVarint(b[pos:])
	if n == 0 {
		return nil, nil, errors.New("обрыв")
	}
	pos += n
	pnOff := pos
	if pnOff+int(length) > len(b) || length < 20 {
		return nil, nil, errors.New("обрезан")
	}
	key, iv, hpKey := quicClientKeys(version, dcid)
	hpb, err := aes.NewCipher(hpKey)
	if err != nil {
		return nil, nil, err
	}
	mask := make([]byte, 16)
	hpb.Encrypt(mask, b[pnOff+4:pnOff+20])
	hdr := make([]byte, pnOff+4)
	copy(hdr, b[:pnOff+4])
	hdr[0] ^= mask[0] & 0x0f
	pnLen := int(hdr[0]&0x03) + 1
	var pn uint64
	for i := 0; i < pnLen; i++ {
		hdr[pnOff+i] ^= mask[1+i]
		pn = pn<<8 | uint64(hdr[pnOff+i])
	}
	hdr = hdr[:pnOff+pnLen]
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, nil, err
	}
	nonce := make([]byte, 12)
	copy(nonce, iv)
	for i := 0; i < 8; i++ {
		nonce[11-i] ^= byte(pn >> (8 * i))
	}
	plain, err := aead.Open(nil, nonce, b[pnOff+pnLen:pnOff+int(length)], hdr)
	if err != nil {
		return nil, nil, errors.New("не расшифровался")
	}
	for p := plain; len(p) > 0; {
		switch t := p[0]; {
		case t == 0x00 || t == 0x01: // PADDING, PING
			p = p[1:]
		case t == 0x02 || t == 0x03: // ACK — разобрать и пропустить
			q := p[1:]
			ok := true
			var cnt uint64
			for i := 0; i < 4 && ok; i++ { // largest, delay, range count, first range
				v, n := quicVarint(q)
				ok = n > 0
				if i == 2 {
					cnt = v
				}
				q = q[n:]
			}
			for i := uint64(0); i < cnt*2 && ok; i++ {
				_, n := quicVarint(q)
				ok = n > 0
				q = q[n:]
			}
			if ok && t == 0x03 {
				for i := 0; i < 3 && ok; i++ {
					_, n := quicVarint(q)
					ok = n > 0
					q = q[n:]
				}
			}
			if !ok {
				return dcid, frags, nil
			}
			p = q
		case t == 0x06: // CRYPTO
			off, n1 := quicVarint(p[1:])
			if n1 == 0 {
				return dcid, frags, nil
			}
			l, n2 := quicVarint(p[1+n1:])
			start := 1 + n1 + n2
			if n2 == 0 || start+int(l) > len(p) {
				return dcid, frags, nil
			}
			frags = append(frags, CryptoFragment{Offset: off, Data: append([]byte(nil), p[start:start+int(l)]...)})
			p = p[start+int(l):]
		default:
			return dcid, frags, nil
		}
	}
	return dcid, frags, nil
}

// assembleCrypto — непрерывное начало потока CRYPTO с нулевого смещения.
func assembleCrypto(frags []CryptoFragment) []byte {
	var out []byte
	for progress := true; progress; {
		progress = false
		for _, f := range frags {
			end := f.Offset + uint64(len(f.Data))
			if f.Offset <= uint64(len(out)) && end > uint64(len(out)) {
				out = append(out, f.Data[uint64(len(out))-f.Offset:]...)
				progress = true
			}
		}
	}
	return out
}
