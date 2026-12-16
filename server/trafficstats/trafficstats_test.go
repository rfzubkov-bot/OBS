package trafficstats

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/tls"
	"encoding/binary"
	"encoding/hex"
	"net"
	"net/netip"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func mustPrefixes(t *testing.T, s ...string) []netip.Prefix {
	t.Helper()
	var out []netip.Prefix
	for _, x := range s {
		out = append(out, netip.MustParsePrefix(x))
	}
	return out
}

func testRules(t *testing.T, primary Method, loc *time.Location) *Rules {
	return NewRules(mustPrefixes(t, "5.0.0.0/16", "5.1.0.0/16", "95.0.0.0/8"),
		[]string{"vk.com", "yandex.net"}, []string{"google.com", "google.ru"}, primary, loc)
}

// ── страна по IP ──

func TestIsRussianIP(t *testing.T) {
	r := testRules(t, Combined, nil)
	for ip, want := range map[string]bool{
		"5.0.0.1": true, "5.1.255.255": true, "5.2.0.0": false, // 5.0/16 и 5.1/16 слиты
		"95.213.1.1": true, "94.255.255.255": false, "8.8.8.8": false,
		"2a00::1": false,
	} {
		if got := r.IsRussianIP(netip.MustParseAddr(ip)); got != want {
			t.Errorf("%s: %v, ждали %v", ip, got, want)
		}
	}
	if r.RangeCount() != 2 {
		t.Errorf("диапазонов %d, ждали 2 после слияния", r.RangeCount())
	}
}

// ── страна по домену и комбинированный ──

func TestClassify(t *testing.T) {
	r := testRules(t, Combined, nil)
	ru := netip.MustParseAddr("95.1.1.1")
	fo := netip.MustParseAddr("8.8.8.8")
	cases := []struct {
		ip     netip.Addr
		domain string
		want   [3]Category // ip, domain, combined
	}{
		{ru, "", [3]Category{Russia, Russia, Russia}},          // домена нет — всё по IP
		{fo, "", [3]Category{Foreign, Foreign, Foreign}},
		{fo, "sberbank.ru", [3]Category{Foreign, Russia, Russia}}, // зона .ru на зарубежном CDN
		{fo, "госуслуги.рф", [3]Category{Foreign, Russia, Russia}},
		{fo, "xn--p1ai", [3]Category{Foreign, Russia, Russia}},
		{fo, "forum.example.su", [3]Category{Foreign, Russia, Russia}},
		{ru, "example.com", [3]Category{Russia, Foreign, Russia}},  // .com на российском IP
		{fo, "example.com", [3]Category{Foreign, Foreign, Foreign}},
		{fo, "sun9-1.userapi.vk.com", [3]Category{Foreign, Russia, Russia}}, // поддомен из списка
		{ru, "www.google.com", [3]Category{Russia, Foreign, Foreign}},       // список главнее IP
		{ru, "google.ru", [3]Category{Russia, Foreign, Foreign}},            // список главнее зоны
		{fo, "VK.COM.", [3]Category{Foreign, Russia, Russia}},
	}
	for _, c := range cases {
		if got := r.Classify(c.ip, c.domain); got != c.want {
			t.Errorf("%s %q: %v, ждали %v", c.ip, c.domain, got, c.want)
		}
	}
}

func TestNormalizeDomain(t *testing.T) {
	for in, want := range map[string]string{
		"WWW.Example.COM.": "www.example.com", "*.vk.com": "vk.com", "  ": "",
		"почта.рф": "xn--80a1acny.xn--p1ai",
	} {
		if got := NormalizeDomain(in); got != want {
			t.Errorf("%q → %q, ждали %q", in, got, want)
		}
	}
}

func TestParseMethodAndNet(t *testing.T) {
	if m, ok := ParseMethod("домен"); !ok || m != ByDomain {
		t.Fatal("домен")
	}
	if _, ok := ParseMethod("xx"); ok {
		t.Fatal("xx")
	}
	if ParseNetType("cell") != NetCell || ParseNetType("wifi") != NetWifi || ParseNetType("") != NetUnknown {
		t.Fatal("net")
	}
}

// ── подсчёт ──

type acctEnv struct {
	a   *Accountant
	now time.Time
}

var (
	cliA = netip.MustParseAddr("10.70.0.2")
	cliB = netip.MustParseAddr("10.70.0.3")
	srv  = netip.MustParseAddr("10.70.66.1")
)

func newAcct(t *testing.T, loc *time.Location) *acctEnv {
	e := &acctEnv{now: time.Date(2026, 12, 10, 12, 0, 0, 0, time.UTC)}
	e.a = NewAccountant(testRules(t, Combined, loc))
	e.a.Now = func() time.Time { return e.now }
	e.a.ClientOf = func(ip netip.Addr) (Client, bool) {
		switch ip {
		case cliA:
			return Client{"keyA", "devA"}, true
		case cliB:
			return Client{"keyB", "devB"}, true
		}
		return Client{}, false
	}
	e.a.DomainOf = func(k FlowKey) string {
		if k.Dst.Port() == 443 && k.Dst.Addr() == netip.MustParseAddr("8.8.4.4") {
			return "ya.ru"
		}
		return ""
	}
	e.a.Ignore = func(dst netip.Addr) bool { return dst == srv }
	return e
}

func flow(id uint32, src netip.Addr, dst string, orig, reply uint64) FlowSample {
	return FlowSample{
		Key:  FlowKey{ID: id, Proto: ProtoTCP, Src: netip.AddrPortFrom(src, 40000+uint16(id)), Dst: netip.MustParseAddrPort(dst)},
		Orig: orig, Reply: reply,
	}
}

func get(m map[BucketKey]Bytes, cfg, month string, meth Method, c Category) Bytes {
	return m[BucketKey{cfg, month, meth, c}]
}

func TestAccountingDeltasAndMobileOnly(t *testing.T) {
	e := newAcct(t, time.UTC)
	e.a.SetNetType("devA", NetCell)
	// devB не сообщил тип сети — не считается.
	e.a.Observe([]FlowSample{
		flow(1, cliA, "95.1.1.1:443", 100, 1000),
		flow(2, cliA, "8.8.8.8:443", 10, 50),
		flow(3, cliB, "95.1.1.1:443", 5, 5),
		flow(4, cliA, "10.70.66.1:56000", 7, 7),  // сам сервер — не считается
		flow(5, netip.MustParseAddr("1.2.3.4"), "95.1.1.1:443", 7, 7), // не клиент
	}, true)
	e.a.Observe([]FlowSample{
		flow(1, cliA, "95.1.1.1:443", 150, 3000),
		flow(2, cliA, "8.8.8.8:443", 10, 50), // без изменений
		flow(3, cliB, "95.1.1.1:443", 9, 9),
	}, true)
	d := e.a.Drain()
	if b := get(d, "keyA", "2026-12", ByIP, Russia); b != (Bytes{In: 3000, Out: 150}) {
		t.Errorf("Россия по IP: %+v", b)
	}
	if b := get(d, "keyA", "2026-12", ByIP, Foreign); b != (Bytes{In: 50, Out: 10}) {
		t.Errorf("зарубеж по IP: %+v", b)
	}
	for k := range d {
		if k.Config != "keyA" {
			t.Errorf("лишняя строка %+v", k)
		}
	}
	if len(e.a.Drain()) != 0 {
		t.Error("Drain не обнулил")
	}
}

func TestDomainUsedForClassification(t *testing.T) {
	e := newAcct(t, time.UTC)
	e.a.SetNetType("devA", NetCell)
	e.a.Observe([]FlowSample{flow(1, cliA, "8.8.4.4:443", 1, 2)}, true)
	d := e.a.Drain()
	if get(d, "keyA", "2026-12", ByIP, Foreign).In != 2 || get(d, "keyA", "2026-12", ByDomain, Russia).In != 2 ||
		get(d, "keyA", "2026-12", Combined, Russia).In != 2 {
		t.Errorf("ya.ru на зарубежном IP: %+v", d)
	}
}

func TestWifiToMobileMidSession(t *testing.T) {
	e := newAcct(t, time.UTC)
	e.a.SetNetType("devA", NetWifi)
	e.a.Observe([]FlowSample{flow(1, cliA, "95.1.1.1:443", 0, 1000)}, true) // Wi-Fi: не считается
	// Переход на мобильную: сначала свежий дамп (накопленное — на Wi-Fi), потом смена типа.
	e.a.Observe([]FlowSample{flow(1, cliA, "95.1.1.1:443", 0, 1500)}, true)
	if !e.a.SetNetType("devA", NetCell) {
		t.Fatal("тип не сменился")
	}
	e.a.Observe([]FlowSample{flow(1, cliA, "95.1.1.1:443", 0, 1800)}, true)
	if b := get(e.a.Drain(), "keyA", "2026-12", ByIP, Russia); b.In != 300 {
		t.Errorf("после перехода на мобильную ждали 300, получили %d", b.In)
	}
	// И обратно на Wi-Fi.
	e.a.Observe([]FlowSample{flow(1, cliA, "95.1.1.1:443", 0, 2000)}, true)
	e.a.SetNetType("devA", NetWifi)
	e.a.Observe([]FlowSample{flow(1, cliA, "95.1.1.1:443", 0, 9000)}, true)
	if b := get(e.a.Drain(), "keyA", "2026-12", ByIP, Russia); b.In != 200 {
		t.Errorf("до возврата на Wi-Fi ждали 200, получили %d", b.In)
	}
	if e.a.SetNetType("devA", NetWifi) {
		t.Error("повтор того же типа — не смена")
	}
}

func TestDestroyedAndRestartedCounters(t *testing.T) {
	e := newAcct(t, time.UTC)
	e.a.SetNetType("devA", NetCell)
	e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 10, 100)}, true)
	e.a.Destroyed(flow(1, cliA, "8.8.8.8:443", 15, 160))   // хвост закрытого
	e.a.Destroyed(flow(2, cliA, "8.8.8.8:53", 1, 2))       // короткое, в дамп не попало
	e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 3, 4)}, true) // тот же id заново — новое соединение
	b := get(e.a.Drain(), "keyA", "2026-12", ByIP, Foreign)
	if b != (Bytes{In: 100 + 60 + 2 + 4, Out: 10 + 5 + 1 + 3}) {
		t.Errorf("%+v", b)
	}
	if e.a.FlowCount() != 1 {
		t.Errorf("соединений %d", e.a.FlowCount())
	}
}

func TestFullDumpForgetsClosed(t *testing.T) {
	e := newAcct(t, time.UTC)
	e.a.SetNetType("devA", NetCell)
	e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 1, 1), flow(2, cliA, "8.8.8.8:443", 1, 1)}, true)
	e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 1, 1)}, true)
	if e.a.FlowCount() != 1 {
		t.Errorf("закрытое не забыто: %d", e.a.FlowCount())
	}
}

func TestRulesChangeAppliesToNewFlows(t *testing.T) {
	e := newAcct(t, time.UTC)
	e.a.SetNetType("devA", NetCell)
	e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 0, 10)}, true)
	e.a.SetRules(NewRules(mustPrefixes(t, "8.8.8.0/24"), nil, nil, ByIP, time.UTC))
	e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 0, 20), flow(2, cliA, "8.8.8.8:443", 0, 5)}, true)
	d := e.a.Drain()
	if get(d, "keyA", "2026-12", ByIP, Foreign).In != 20 || get(d, "keyA", "2026-12", ByIP, Russia).In != 5 {
		t.Errorf("%+v", d)
	}
}

// ── смена месяца и часовые пояса ──

func TestMonthBoundaryTimezones(t *testing.T) {
	msk := LoadLocation("Europe/Moscow")
	// 30 ноября 21:30 UTC = 1 декабря 00:30 по Москве.
	at := time.Date(2026, 11, 30, 21, 30, 0, 0, time.UTC)
	if MonthKey(at, msk) != "2026-12" || MonthKey(at, time.UTC) != "2026-11" {
		t.Fatalf("%s / %s", MonthKey(at, msk), MonthKey(at, time.UTC))
	}
	next := NextMonthStart(time.Date(2026, 12, 31, 20, 59, 0, 0, time.UTC), msk)
	if !next.Equal(time.Date(2026, 12, 31, 21, 0, 0, 0, time.UTC)) {
		t.Fatalf("начало января по Москве: %s", next.UTC())
	}
	if NextMonthStart(time.Date(2026, 12, 15, 0, 0, 0, 0, time.UTC), time.UTC).Format("2006-01-02") != "2027-01-01" {
		t.Fatal("переход года")
	}

	for _, c := range []struct {
		loc       *time.Location
		wantFirst string
	}{{msk, "2026-12"}, {time.UTC, "2026-11"}} {
		e := newAcct(t, c.loc)
		e.a.SetNetType("devA", NetCell)
		e.now = time.Date(2026, 11, 30, 20, 59, 0, 0, time.UTC) // 23:59 по Москве
		e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 0, 100)}, true)
		e.now = at // 00:30 по Москве — уже декабрь, по UTC ещё ноябрь
		e.a.Observe([]FlowSample{flow(1, cliA, "8.8.8.8:443", 0, 150)}, true)
		d := e.a.Drain()
		if get(d, "keyA", "2026-11", ByIP, Foreign).In != 100+map[bool]uint64{true: 0, false: 50}[c.wantFirst == "2026-12"] {
			t.Errorf("%s: ноябрь %+v", c.loc, d)
		}
		if c.wantFirst == "2026-12" && get(d, "keyA", "2026-12", ByIP, Foreign).In != 50 {
			t.Errorf("%s: декабрь %+v", c.loc, d)
		}
	}
}

// ── DNS ──

func dnsAnswer(t *testing.T, name string, ttl uint32, ips ...string) []byte {
	t.Helper()
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{Response: true, RCode: dnsmessage.RCodeSuccess})
	b.EnableCompression()
	n := dnsmessage.MustNewName(name)
	b.StartQuestions()
	b.Question(dnsmessage.Question{Name: n, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET})
	b.StartAnswers()
	cname := dnsmessage.MustNewName("edge.cdn.example.net.")
	b.CNAMEResource(dnsmessage.ResourceHeader{Name: n, Type: dnsmessage.TypeCNAME, Class: dnsmessage.ClassINET, TTL: 600},
		dnsmessage.CNAMEResource{CNAME: cname})
	for _, ip := range ips {
		a := netip.MustParseAddr(ip).As4()
		b.AResource(dnsmessage.ResourceHeader{Name: cname, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: ttl},
			dnsmessage.AResource{A: a})
	}
	out, err := b.Finish()
	if err != nil {
		t.Fatal(err)
	}
	return out
}

func TestParseDNSResponse(t *testing.T) {
	ans, err := ParseDNSResponse(dnsAnswer(t, "Ya.RU.", 60, "5.255.255.70", "77.88.55.242"))
	if err != nil {
		t.Fatal(err)
	}
	if ans.Name != "ya.ru" || len(ans.IPs) != 2 || ans.TTL != 60 {
		t.Fatalf("%+v", ans)
	}
}

// ── IP-пакеты для DomainTracker ──

func ipv4Packet(proto uint8, src, dst netip.AddrPort, seq uint32, payload []byte) []byte {
	var l4 []byte
	if proto == ProtoTCP {
		l4 = make([]byte, 20)
		binary.BigEndian.PutUint16(l4[0:], src.Port())
		binary.BigEndian.PutUint16(l4[2:], dst.Port())
		binary.BigEndian.PutUint32(l4[4:], seq)
		l4[12] = 5 << 4
	} else {
		l4 = make([]byte, 8)
		binary.BigEndian.PutUint16(l4[0:], src.Port())
		binary.BigEndian.PutUint16(l4[2:], dst.Port())
		binary.BigEndian.PutUint16(l4[4:], uint16(8+len(payload)))
	}
	l4 = append(l4, payload...)
	h := make([]byte, 20)
	h[0] = 0x45
	binary.BigEndian.PutUint16(h[2:], uint16(20+len(l4)))
	h[8] = 64
	h[9] = proto
	s, d := src.Addr().As4(), dst.Addr().As4()
	copy(h[12:], s[:])
	copy(h[16:], d[:])
	return append(h, l4...)
}

func isTunnel(a netip.Addr) bool { return netip.MustParsePrefix("10.70.0.0/16").Contains(a) }

func TestTrackerDNS(t *testing.T) {
	tr := NewDomainTracker(isTunnel)
	now := time.Date(2026, 12, 1, 0, 0, 0, 0, time.UTC)
	tr.Now = func() time.Time { return now }
	resolver := netip.MustParseAddrPort("8.8.8.8:53")
	client := netip.AddrPortFrom(cliA, 5353)
	tr.HandlePacket(ipv4Packet(ProtoUDP, resolver, client, 0, dnsAnswer(t, "ya.ru.", 30, "5.255.255.70")))
	k := FlowKey{Proto: ProtoTCP, Src: netip.AddrPortFrom(cliA, 40000), Dst: netip.MustParseAddrPort("5.255.255.70:443")}
	if got := tr.Lookup(k); got != "ya.ru" {
		t.Fatalf("Lookup: %q", got)
	}
	// Другой клиент этот ответ не получал.
	k2 := k
	k2.Src = netip.AddrPortFrom(cliB, 40000)
	if got := tr.Lookup(k2); got != "" {
		t.Fatalf("чужой клиент: %q", got)
	}
	// TTL 30 с растягивается до 10 минут, потом запись уходит.
	now = now.Add(9 * time.Minute)
	if tr.Lookup(k) != "ya.ru" {
		t.Fatal("рано забыл")
	}
	now = now.Add(2 * time.Minute)
	tr.Prune()
	if tr.Lookup(k) != "" {
		t.Fatal("не забыл")
	}
	if dn, _ := tr.Sizes(); dn != 0 {
		t.Fatal("Prune")
	}
}

// clientHello — настоящий ClientHello из crypto/tls (с постквантовым ключом он
// больше одного пакета, как у Chrome).
func clientHello(t *testing.T, sni string) []byte {
	t.Helper()
	c, s := net.Pipe()
	done := make(chan []byte)
	go func() {
		buf := make([]byte, 64<<10)
		var got []byte
		s.SetReadDeadline(time.Now().Add(2 * time.Second))
		for {
			n, err := s.Read(buf)
			got = append(got, buf[:n]...)
			if err != nil || len(got) >= 5 && len(got) >= 5+int(binary.BigEndian.Uint16(got[3:5])) {
				break
			}
		}
		s.Close()
		done <- got
	}()
	go func() {
		_ = tls.Client(c, &tls.Config{ServerName: sni, InsecureSkipVerify: true}).Handshake()
		c.Close()
	}()
	return <-done
}

func TestClientHelloSNI(t *testing.T) {
	rec := clientHello(t, "Www.YouTube.com")
	hs, err := TLSRecordsPayload(rec)
	if err != nil {
		t.Fatal(err)
	}
	name, err := ClientHelloSNI(hs)
	if err != nil || name != "www.youtube.com" {
		t.Fatalf("%q %v", name, err)
	}
	if _, err := ClientHelloSNI(hs[:40]); err != ErrNeedMore {
		t.Fatalf("обрезанный: %v", err)
	}
}

func TestTrackerTLSAcrossSegments(t *testing.T) {
	rec := clientHello(t, "rutube.ru")
	if len(rec) < 600 {
		t.Fatalf("ClientHello %d байт", len(rec))
	}
	tr := NewDomainTracker(isTunnel)
	src := netip.AddrPortFrom(cliA, 41000)
	dst := netip.MustParseAddrPort("95.1.1.1:443")
	isn := uint32(0xfffffff0) // переход seq через ноль
	cut := len(rec) / 2
	// Второй сегмент приходит раньше первого.
	tr.HandlePacket(ipv4Packet(ProtoTCP, src, dst, isn+1+uint32(cut), rec[cut:]))
	k := FlowKey{Proto: ProtoTCP, Src: src, Dst: dst}
	if tr.Lookup(k) != "" {
		t.Fatal("рано")
	}
	tr.HandlePacket(ipv4Packet(ProtoTCP, src, dst, isn+1, rec[:cut]))
	if got := tr.Lookup(k); got != "rutube.ru" {
		t.Fatalf("SNI: %q", got)
	}
}

// ── QUIC ──

func TestQUICKeysRFC9001(t *testing.T) {
	dcid, _ := hex.DecodeString("8394c8f03e515708")
	key, iv, hp := quicClientKeys(quicV1, dcid)
	if hex.EncodeToString(key) != "1f369613dd76d5467730efcbe3b1a22d" ||
		hex.EncodeToString(iv) != "fa044b2f42a3fd3b46fb255c" ||
		hex.EncodeToString(hp) != "9f50449e04a0e810283a1e9933adedd2" {
		t.Fatalf("ключи v1: %x %x %x", key, iv, hp)
	}
}

// sealInitial — Initial клиента (как в RFC 9001 §5), для проверки разбора.
func sealInitial(t *testing.T, version uint32, dcid []byte, pn uint32, frames []byte) []byte {
	t.Helper()
	key, iv, hpKey := quicClientKeys(version, dcid)
	for len(frames) < 1100 {
		frames = append(frames, 0) // PADDING
	}
	first := byte(0xc0 | 0x03) // длинный заголовок, Initial v1, номер пакета 4 байта
	if version == quicV2 {
		first = 0xc0 | 0x10 | 0x03
	}
	hdr := []byte{first}
	hdr = binary.BigEndian.AppendUint32(hdr, version)
	hdr = append(hdr, byte(len(dcid)))
	hdr = append(hdr, dcid...)
	hdr = append(hdr, 0, 0) // SCID пустой, токена нет
	length := 4 + len(frames) + 16
	hdr = append(hdr, 0x40|byte(length>>8), byte(length))
	pnOff := len(hdr)
	hdr = binary.BigEndian.AppendUint32(hdr, pn)
	block, _ := aes.NewCipher(key)
	aead, _ := cipher.NewGCM(block)
	nonce := append([]byte(nil), iv...)
	for i := 0; i < 8; i++ {
		nonce[11-i] ^= byte(uint64(pn) >> (8 * i))
	}
	pkt := aead.Seal(append([]byte(nil), hdr...), nonce, frames, hdr)
	hpb, _ := aes.NewCipher(hpKey)
	mask := make([]byte, 16)
	hpb.Encrypt(mask, pkt[pnOff+4:pnOff+20])
	pkt[0] ^= mask[0] & 0x0f
	for i := 0; i < 4; i++ {
		pkt[pnOff+i] ^= mask[1+i]
	}
	return pkt
}

func cryptoFrame(off int, data []byte) []byte {
	f := []byte{0x06, 0x80 | byte(off>>24&0x3f), byte(off >> 16), byte(off >> 8), byte(off)}
	f = append(f, 0x40|byte(len(data)>>8), byte(len(data)))
	return append(f, data...)
}

func TestTrackerQUICAcrossPackets(t *testing.T) {
	for _, version := range []uint32{quicV1, quicV2} {
		hs, err := TLSRecordsPayload(clientHello(t, "rr3---sn-abc.googlevideo.com"))
		if err != nil {
			t.Fatal(err)
		}
		dcid := []byte{1, 2, 3, 4, 5, 6, 7, 8}
		cut := len(hs) / 2
		// Как Chrome: куски не по порядку, вперемешку с PING.
		p1 := sealInitial(t, version, dcid, 0, append([]byte{0x01}, cryptoFrame(cut, hs[cut:])...))
		p2 := sealInitial(t, version, dcid, 1, append(cryptoFrame(0, hs[:cut]), 0x01))
		if _, frags, err := QUICInitial(p1); err != nil || len(frags) != 1 || frags[0].Offset != uint64(cut) {
			t.Fatalf("v%x: %v %+v", version, err, frags)
		}
		tr := NewDomainTracker(isTunnel)
		src := netip.AddrPortFrom(cliA, 50000)
		dst := netip.MustParseAddrPort("142.250.1.1:443")
		tr.HandlePacket(ipv4Packet(ProtoUDP, src, dst, 0, p1))
		tr.HandlePacket(ipv4Packet(ProtoUDP, src, dst, 0, p2))
		if got := tr.Lookup(FlowKey{Proto: ProtoUDP, Src: src, Dst: dst}); got != "rr3---sn-abc.googlevideo.com" {
			t.Fatalf("v%x: SNI %q", version, got)
		}
	}
}

func TestQUICGarbage(t *testing.T) {
	if _, _, err := QUICInitial(bytes.Repeat([]byte{0xc3}, 1200)); err == nil {
		t.Fatal("мусор разобран")
	}
	if _, _, err := QUICInitial([]byte{0x40, 1, 2}); err == nil {
		t.Fatal("короткий заголовок")
	}
}

// ── RIPE ──

func TestParseDelegated(t *testing.T) {
	data := strings.Join([]string{
		"2|ripencc|20261215|1|19830705|20261214|+0100",
		"ripencc|*|ipv4|*|90000|summary",
		"ripencc|RU|ipv4|2.56.88.0|1024|20190826|allocated|abc",
		"ripencc|RU|ipv4|5.8.0.0|768|20120101|assigned",
		"ripencc|DE|ipv4|5.9.0.0|65536|20110101|allocated",
		"ripencc|RU|ipv6|2a00:1fa0::|32|20120101|allocated",
		"ripencc|RU|ipv4|5.10.0.0|256|20120101|available",
	}, "\n")
	nets, err := ParseDelegated(strings.NewReader(data), "RU")
	if err != nil {
		t.Fatal(err)
	}
	var got []string
	for _, n := range nets {
		got = append(got, n.String())
	}
	if strings.Join(got, " ") != "2.56.88.0/22 5.8.0.0/23 5.8.2.0/24" {
		t.Fatalf("%v", got)
	}
}

// ── хранилище и смена основного способа ──

func TestStoreAndPrimaryMethod(t *testing.T) {
	st, err := OpenStore(filepath.Join(t.TempDir(), "stats.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	r, err := st.LoadRules()
	if err != nil {
		t.Fatal(err)
	}
	if r.Primary != Combined || r.Loc.String() != "Europe/Moscow" {
		t.Fatalf("по умолчанию: %v %v", r.Primary, r.Loc)
	}
	if r.DomainCategory("sun1.userapi.com") != Russia || r.DomainCategory("googlevideo.com") != Foreign {
		t.Fatal("стартовые списки")
	}
	v := st.RulesVersion()
	if err := st.SetSetting(SettingPrimary, ByIP.String()); err != nil {
		t.Fatal(err)
	}
	if st.RulesVersion() <= v {
		t.Fatal("версия правил не выросла")
	}
	if r, _ := st.LoadRules(); r.Primary != ByIP {
		t.Fatal("основной способ не сменился")
	}
	if err := st.SetDomain("пример.рф", Foreign); err != nil {
		t.Fatal(err)
	}
	if r, _ := st.LoadRules(); r.DomainCategory("www.пример.рф") != Foreign {
		t.Fatal("домен из консоли")
	}
	if ok, _ := st.DeleteDomain("пример.рф"); !ok {
		t.Fatal("удаление")
	}
	if err := st.ReplaceRUNets(mustPrefixes(t, "95.0.0.0/8"), time.Now()); err != nil {
		t.Fatal(err)
	}
	if r, _ := st.LoadRules(); !r.IsRussianIP(netip.MustParseAddr("95.1.2.3")) || st.RUNetCount() != 1 {
		t.Fatal("диапазоны")
	}

	at := time.Unix(1_800_000_000, 0)
	b := map[BucketKey]Bytes{
		{"keyA", "2026-12", ByIP, Russia}:      {In: 100, Out: 10},
		{"keyA", "2026-12", ByIP, Foreign}:     {In: 50, Out: 5},
		{"keyA", "2026-12", Combined, Russia}:  {In: 150, Out: 15},
		{"keyB", "2026-11", ByDomain, Foreign}: {In: 1, Out: 1},
	}
	if err := st.AddBuckets(b, at); err != nil {
		t.Fatal(err)
	}
	if err := st.AddBuckets(map[BucketKey]Bytes{{"keyA", "2026-12", ByIP, Russia}: {In: 1, Out: 1}}, at.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	_ = st.SetConfigLabels(map[string]string{"keyA": "Иван"})
	one, err := st.ConfigOne("keyA", "2026-12")
	if err != nil {
		t.Fatal(err)
	}
	ip := one.Methods[ByIP]
	if ip.Russia() != 112 || ip.Foreign() != 55 || ip.Total() != 167 || one.Methods[Combined].Russia() != 165 || one.Label != "Иван" {
		t.Fatalf("%+v", one)
	}
	if one.Updated != at.Add(time.Minute).Unix() {
		t.Fatal("время обновления")
	}
	all, _ := st.Month("2026-12")
	if len(all) != 1 {
		t.Fatalf("месяц: %+v", all)
	}
	months, _ := st.Months()
	if strings.Join(months, ",") != "2026-12,2026-11" {
		t.Fatalf("архив: %v", months)
	}
	if empty, _ := st.ConfigOne("nobody", "2026-12"); empty.Methods[ByIP].Total() != 0 {
		t.Fatal("пустой")
	}
}
