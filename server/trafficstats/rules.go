// Package trafficstats считает трафик клиентов «Россия / зарубеж» по мобильному
// интернету: классификация соединений тремя способами, приращения байтов по
// conntrack, календарные месяцы, хранение в SQLite. Пакет не зависит от Linux:
// снятие conntrack и NFLOG живёт в сервере, здесь только логика и её тесты.
package trafficstats

import (
	"net/netip"
	"sort"
	"strings"
	"time"

	"golang.org/x/net/idna"
)

// Category — куда отнесено соединение.
type Category uint8

const (
	Unknown Category = iota
	Russia
	Foreign
)

func (c Category) String() string {
	switch c {
	case Russia:
		return "ru"
	case Foreign:
		return "foreign"
	}
	return "unknown"
}

// Method — способ классификации. Считаются всегда все три, основной только
// выбирает, что увидит клиент.
type Method uint8

const (
	ByIP Method = iota
	ByDomain
	Combined
)

// Methods — все способы по порядку (индекс = Method).
var Methods = [...]Method{ByIP, ByDomain, Combined}

func (m Method) String() string {
	switch m {
	case ByDomain:
		return "domain"
	case Combined:
		return "combined"
	}
	return "ip"
}

// ParseMethod: ip / domain / combined (и русские «ip», «домен», «комб…»).
func ParseMethod(s string) (Method, bool) {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "ip", "по ip":
		return ByIP, true
	case "domain", "домен", "по домену":
		return ByDomain, true
	case "combined", "комбинированный", "комб":
		return Combined, true
	}
	return ByIP, false
}

// DefaultTimezone — часовой пояс календарного месяца по умолчанию.
const DefaultTimezone = "Europe/Moscow"

type ipRange struct{ lo, hi uint32 }

// Rules — неизменяемый набор правил; новый набор подменяет старый целиком.
type Rules struct {
	ru             []ipRange
	ruDomains      map[string]struct{}
	foreignDomains map[string]struct{}
	Primary        Method
	Loc            *time.Location
}

// NewRules собирает правила. Диапазоны РФ — только IPv4 (туннель клиентов IPv4).
func NewRules(ruNets []netip.Prefix, ruDomains, foreignDomains []string, primary Method, loc *time.Location) *Rules {
	if loc == nil {
		loc = time.UTC
	}
	r := &Rules{
		ruDomains:      make(map[string]struct{}, len(ruDomains)),
		foreignDomains: make(map[string]struct{}, len(foreignDomains)),
		Primary:        primary,
		Loc:            loc,
	}
	for _, p := range ruNets {
		p = p.Masked()
		if !p.Addr().Is4() {
			continue
		}
		lo := v4(p.Addr())
		size := uint64(1) << (32 - p.Bits())
		r.ru = append(r.ru, ipRange{lo, uint32(uint64(lo) + size - 1)})
	}
	sort.Slice(r.ru, func(i, j int) bool { return r.ru[i].lo < r.ru[j].lo })
	// Слить пересекающиеся и соседние диапазоны: поиск идёт по одному.
	merged := r.ru[:0]
	for _, x := range r.ru {
		if n := len(merged); n > 0 && uint64(x.lo) <= uint64(merged[n-1].hi)+1 {
			if x.hi > merged[n-1].hi {
				merged[n-1].hi = x.hi
			}
			continue
		}
		merged = append(merged, x)
	}
	r.ru = merged
	for _, d := range ruDomains {
		if d = NormalizeDomain(d); d != "" {
			r.ruDomains[d] = struct{}{}
		}
	}
	for _, d := range foreignDomains {
		if d = NormalizeDomain(d); d != "" {
			r.foreignDomains[d] = struct{}{}
		}
	}
	return r
}

func v4(a netip.Addr) uint32 {
	b := a.As4()
	return uint32(b[0])<<24 | uint32(b[1])<<16 | uint32(b[2])<<8 | uint32(b[3])
}

// RangeCount — сколько диапазонов РФ после слияния (для консоли).
func (r *Rules) RangeCount() int { return len(r.ru) }

// IsRussianIP — адрес в диапазонах РФ.
func (r *Rules) IsRussianIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	if !ip.Is4() || len(r.ru) == 0 {
		return false
	}
	x := v4(ip)
	i := sort.Search(len(r.ru), func(i int) bool { return r.ru[i].hi >= x })
	return i < len(r.ru) && r.ru[i].lo <= x
}

// NormalizeDomain: нижний регистр, без точки в конце, кириллица — в punycode
// (так домен приходит в DNS и SNI: «госуслуги.рф» → «xn--…xn--p1ai»).
func NormalizeDomain(d string) string {
	d = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(d)), ".")
	d = strings.TrimPrefix(d, "*.")
	if d == "" {
		return ""
	}
	for i := 0; i < len(d); i++ {
		if d[i] >= 0x80 {
			if a, err := idna.Lookup.ToASCII(d); err == nil {
				return a
			}
			return d
		}
	}
	return d
}

// Российские доменные зоны: .ru, .su, .рф.
var russianZones = map[string]struct{}{"ru": {}, "su": {}, "xn--p1ai": {}}

// listCategory — только по спискам: самое точное совпадение (домен или его родитель).
func (r *Rules) listCategory(d string) Category {
	for s := d; s != ""; {
		if _, ok := r.ruDomains[s]; ok {
			return Russia
		}
		if _, ok := r.foreignDomains[s]; ok {
			return Foreign
		}
		i := strings.IndexByte(s, '.')
		if i < 0 {
			break
		}
		s = s[i+1:]
	}
	return Unknown
}

func zoneCategory(d string) Category {
	tld := d
	if i := strings.LastIndexByte(d, '.'); i >= 0 {
		tld = d[i+1:]
	}
	if _, ok := russianZones[tld]; ok {
		return Russia
	}
	return Foreign
}

// DomainCategory — «по домену»: списки, затем зона. Unknown — домена нет.
func (r *Rules) DomainCategory(domain string) Category {
	d := NormalizeDomain(domain)
	if d == "" {
		return Unknown
	}
	if c := r.listCategory(d); c != Unknown {
		return c
	}
	return zoneCategory(d)
}

// Classify — все три способа для соединения на ip с доменом domain (может быть пустым).
//
//   - По IP: адрес в диапазонах РФ → Россия, иначе зарубеж.
//   - По домену: списки, затем зона (.ru/.su/.рф → Россия, иная → зарубеж);
//     домена нет → как по IP.
//   - Комбинированный: явные списки доменов главнее всего; иначе Россия, если
//     Россия хотя бы по IP или по зоне домена; иначе зарубеж. Так российский сайт
//     в зоне .com на российском IP и сайт .ru на зарубежном CDN — оба Россия.
func (r *Rules) Classify(ip netip.Addr, domain string) [3]Category {
	ipCat := Foreign
	if r.IsRussianIP(ip) {
		ipCat = Russia
	}
	d := NormalizeDomain(domain)
	var out [3]Category
	out[ByIP] = ipCat
	if d == "" {
		out[ByDomain], out[Combined] = ipCat, ipCat
		return out
	}
	list := r.listCategory(d)
	zone := zoneCategory(d)
	switch {
	case list != Unknown:
		out[ByDomain] = list
	default:
		out[ByDomain] = zone
	}
	switch {
	case list != Unknown:
		out[Combined] = list
	case ipCat == Russia || zone == Russia:
		out[Combined] = Russia
	default:
		out[Combined] = Foreign
	}
	return out
}

// MonthKey — календарный месяц момента t в поясе loc: "2026-12".
func MonthKey(t time.Time, loc *time.Location) string {
	if loc == nil {
		loc = time.UTC
	}
	return t.In(loc).Format("2006-01")
}

// NextMonthStart — начало следующего календарного месяца (00:00 1-го числа в loc).
func NextMonthStart(t time.Time, loc *time.Location) time.Time {
	if loc == nil {
		loc = time.UTC
	}
	l := t.In(loc)
	return time.Date(l.Year(), l.Month()+1, 1, 0, 0, 0, 0, loc)
}

// LoadLocation — пояс по имени, пустое/неизвестное → Europe/Moscow (или UTC).
func LoadLocation(name string) *time.Location {
	if name == "" {
		name = DefaultTimezone
	}
	if loc, err := time.LoadLocation(name); err == nil {
		return loc
	}
	if loc, err := time.LoadLocation(DefaultTimezone); err == nil {
		return loc
	}
	return time.UTC
}
