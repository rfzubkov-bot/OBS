package trafficstats

import (
	"bytes"
	"net/netip"
	"sort"
	"sync"
	"time"
)

// Домены живут только здесь, в памяти: на диск и в журнал не пишутся.

const (
	dnsKeepMin       = 10 * time.Minute
	dnsKeepMax       = 2 * time.Hour
	dnsPerClientMax  = 8192
	sniKeep          = 5 * time.Minute
	sniMax           = 200_000
	assemblyKeep     = 20 * time.Second
	assemblyMax      = 8192
	assemblyMaxBytes = 16 << 10
	assemblyMaxParts = 8
)

type tuple struct {
	Proto    uint8
	Src, Dst netip.AddrPort
}

type named struct {
	name    string
	expires time.Time
}

type segment struct {
	seq  uint32
	data []byte
}

type assembly struct {
	started time.Time
	tcp     []segment
	quic    []CryptoFragment
	size    int
}

// DomainTracker — сопоставление соединений с доменами: ответы DNS (адрес → имя,
// отдельно для каждого клиента) и SNI из начала TLS / QUIC.
type DomainTracker struct {
	mu       sync.Mutex
	dns      map[netip.Addr]map[netip.Addr]named
	sni      map[tuple]named
	assembly map[tuple]*assembly
	isClient func(netip.Addr) bool
	Now      func() time.Time
}

// NewDomainTracker. isClient — адрес из сетей туннеля.
func NewDomainTracker(isClient func(netip.Addr) bool) *DomainTracker {
	return &DomainTracker{
		dns:      make(map[netip.Addr]map[netip.Addr]named),
		sni:      make(map[tuple]named),
		assembly: make(map[tuple]*assembly),
		isClient: isClient,
		Now:      time.Now,
	}
}

func (t *DomainTracker) now() time.Time {
	if t.Now != nil {
		return t.Now()
	}
	return time.Now()
}

// HandlePacket — IPv4-пакет из NFLOG: ответ DNS клиенту или начало соединения клиента.
func (t *DomainTracker) HandlePacket(raw []byte) {
	p, err := ParseIPv4(raw)
	if err != nil {
		return
	}
	switch {
	case p.Proto == ProtoUDP && p.Src.Port() == 53 && t.isClient(p.Dst.Addr()):
		t.noteDNS(p.Dst.Addr(), p.Payload)
	case t.isClient(p.Src.Addr()) && len(p.Payload) > 0:
		t.noteHello(p)
	}
}

func (t *DomainTracker) noteDNS(client netip.Addr, payload []byte) {
	ans, err := ParseDNSResponse(payload)
	if err != nil {
		return
	}
	keep := time.Duration(ans.TTL) * time.Second
	if keep < dnsKeepMin {
		keep = dnsKeepMin
	}
	if keep > dnsKeepMax {
		keep = dnsKeepMax
	}
	exp := t.now().Add(keep)
	t.mu.Lock()
	defer t.mu.Unlock()
	m := t.dns[client]
	if m == nil {
		m = make(map[netip.Addr]named)
		t.dns[client] = m
	}
	for _, ip := range ans.IPs {
		if len(m) >= dnsPerClientMax {
			if _, ok := m[ip]; !ok {
				break
			}
		}
		m[ip] = named{ans.Name, exp}
	}
}

func (t *DomainTracker) noteHello(p Packet) {
	k := tuple{p.Proto, p.Src, p.Dst}
	now := t.now()
	t.mu.Lock()
	defer t.mu.Unlock()
	if _, done := t.sni[k]; done {
		return
	}
	a := t.assembly[k]
	if a == nil {
		if len(t.assembly) >= assemblyMax {
			return
		}
		a = &assembly{started: now}
		t.assembly[k] = a
	}
	var name string
	var err error
	switch p.Proto {
	case ProtoTCP:
		if len(a.tcp) >= assemblyMaxParts {
			delete(t.assembly, k)
			return
		}
		a.tcp = append(a.tcp, segment{p.Seq, append([]byte(nil), p.Payload...)})
		a.size += len(p.Payload)
		name, err = tcpHelloSNI(a.tcp)
	case ProtoUDP:
		_, frags, ferr := QUICInitial(p.Payload)
		if ferr != nil {
			delete(t.assembly, k)
			return
		}
		a.quic = append(a.quic, frags...)
		for _, f := range frags {
			a.size += len(f.Data)
		}
		name, err = ClientHelloSNI(assembleCrypto(a.quic))
	default:
		return
	}
	if err == ErrNeedMore && a.size < assemblyMaxBytes {
		return
	}
	delete(t.assembly, k)
	if err == nil && name != "" && len(t.sni) < sniMax {
		t.sni[k] = named{name, now.Add(sniKeep)}
	}
}

// tcpHelloSNI — сегменты по порядку от наименьшего seq, без дыр, затем ClientHello.
func tcpHelloSNI(segs []segment) (string, error) {
	s := append([]segment(nil), segs...)
	base := s[0].seq
	sort.SliceStable(s, func(i, j int) bool { return int32(s[i].seq-base) < int32(s[j].seq-base) })
	// Начало потока — сегмент, с которого начинается запись TLS.
	start := -1
	for i, x := range s {
		if len(x.data) >= 3 && x.data[0] == 0x16 && x.data[1] == 0x03 {
			start = i
			break
		}
	}
	if start < 0 {
		return "", ErrNeedMore
	}
	var buf bytes.Buffer
	next := s[start].seq
	for _, x := range s[start:] {
		d := int32(x.seq - next)
		if d > 0 {
			break // дыра: дальше не склеить, ждём недостающий сегмент
		}
		if int(-d) >= len(x.data) {
			continue // повтор
		}
		buf.Write(x.data[-d:])
		next = x.seq + uint32(len(x.data))
	}
	hs, err := TLSRecordsPayload(buf.Bytes())
	if err != nil && err != ErrNeedMore {
		return "", err
	}
	name, err2 := ClientHelloSNI(hs)
	if err2 == ErrNeedMore || (err2 != nil && err == ErrNeedMore) {
		return "", ErrNeedMore
	}
	return name, err2
}

// Lookup — домен соединения: SNI, иначе имя из DNS этого клиента; "" — не известен.
func (t *DomainTracker) Lookup(k FlowKey) string {
	now := t.now()
	t.mu.Lock()
	defer t.mu.Unlock()
	if n, ok := t.sni[tuple{k.Proto, k.Src, k.Dst}]; ok && now.Before(n.expires) {
		return n.name
	}
	if m := t.dns[k.Src.Addr()]; m != nil {
		if n, ok := m[k.Dst.Addr()]; ok && now.Before(n.expires) {
			return n.name
		}
	}
	return ""
}

// Prune убирает просроченное. Вызывать раз в минуту.
func (t *DomainTracker) Prune() {
	now := t.now()
	t.mu.Lock()
	defer t.mu.Unlock()
	for c, m := range t.dns {
		for ip, n := range m {
			if !now.Before(n.expires) {
				delete(m, ip)
			}
		}
		if len(m) == 0 {
			delete(t.dns, c)
		}
	}
	for k, n := range t.sni {
		if !now.Before(n.expires) {
			delete(t.sni, k)
		}
	}
	for k, a := range t.assembly {
		if now.Sub(a.started) > assemblyKeep {
			delete(t.assembly, k)
		}
	}
}

// Sizes — сколько записей в памяти (для журнала, без самих доменов).
func (t *DomainTracker) Sizes() (dns, sni int) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for _, m := range t.dns {
		dns += len(m)
	}
	return dns, len(t.sni)
}
