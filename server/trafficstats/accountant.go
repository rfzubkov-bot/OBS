package trafficstats

import (
	"net/netip"
	"strings"
	"sync"
	"time"
)

// NetType — через какую сеть телефона идёт туннель (сообщает приложение).
type NetType uint8

const (
	NetUnknown NetType = iota
	NetCell
	NetWifi
	NetOther
)

func (n NetType) String() string {
	switch n {
	case NetCell:
		return "cell"
	case NetWifi:
		return "wifi"
	case NetOther:
		return "other"
	}
	return "unknown"
}

// ParseNetType: cell / wifi / other; иное — NetUnknown.
func ParseNetType(s string) NetType {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "cell", "cellular", "mobile":
		return NetCell
	case "wifi", "wi-fi":
		return NetWifi
	case "other", "ethernet":
		return NetOther
	}
	return NetUnknown
}

// FlowKey — соединение conntrack: id ядра и исходный кортеж (id может повториться).
type FlowKey struct {
	ID    uint32
	Proto uint8
	Src   netip.AddrPort // клиент (адрес в туннеле)
	Dst   netip.AddrPort // куда он соединяется
}

// FlowSample — счётчики соединения: Orig — от клиента (исход), Reply — к клиенту (вход).
type FlowSample struct {
	Key         FlowKey
	Orig, Reply uint64
}

// Client — чей адрес в туннеле: конфиг (ключ) и устройство.
type Client struct {
	Config string
	Device string
}

// BucketKey — строка статистики.
type BucketKey struct {
	Config   string
	Month    string
	Method   Method
	Category Category
}

// Bytes — вход (к клиенту) и исход (от клиента).
type Bytes struct{ In, Out uint64 }

type flowState struct {
	client      Client
	cats        [3]Category
	orig, reply uint64
	seen        uint64
}

// Accountant переводит счётчики conntrack в приращения по конфигам. Только
// мобильная сеть: приращения при Wi-Fi и «неизвестно» отбрасываются, но базу
// счётчиков соединения сдвигают, чтобы не посчитаться позже.
type Accountant struct {
	mu      sync.Mutex
	rules   *Rules
	flows   map[FlowKey]*flowState
	netType map[string]NetType
	pending map[BucketKey]*Bytes
	gen     uint64

	// ClientOf — чей адрес в туннеле; false — не клиент (соединение не считается).
	ClientOf func(ip netip.Addr) (Client, bool)
	// DomainOf — домен соединения (SNI или DNS), "" — не известен.
	DomainOf func(k FlowKey) string
	// Ignore — служебные адреса назначения (сам сервер, сети туннеля).
	Ignore func(dst netip.Addr) bool
	// Now — часы (подменяются в тестах).
	Now func() time.Time
}

// NewAccountant — пустой учёт с правилами r.
func NewAccountant(r *Rules) *Accountant {
	return &Accountant{
		rules:   r,
		flows:   make(map[FlowKey]*flowState),
		netType: make(map[string]NetType),
		pending: make(map[BucketKey]*Bytes),
		Now:     time.Now,
	}
}

// SetRules подменяет правила: новые соединения классифицируются по ним.
func (a *Accountant) SetRules(r *Rules) {
	a.mu.Lock()
	a.rules = r
	a.mu.Unlock()
}

// Rules — текущие правила.
func (a *Accountant) Rules() *Rules {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.rules
}

// NetTypeOf — текущий тип сети устройства.
func (a *Accountant) NetTypeOf(device string) NetType {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.netType[device]
}

// SetNetType меняет тип сети устройства. Вызывающий ДО этого снимает свежий
// дамп conntrack (Observe), чтобы накопленное ушло на старый тип. Возвращает,
// сменился ли тип.
func (a *Accountant) SetNetType(device string, t NetType) bool {
	if device == "" {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.netType[device] == t {
		return false
	}
	a.netType[device] = t
	return true
}

// ForgetDevice — устройство удалено.
func (a *Accountant) ForgetDevice(device string) {
	a.mu.Lock()
	delete(a.netType, device)
	a.mu.Unlock()
}

func (a *Accountant) now() time.Time {
	if a.Now != nil {
		return a.Now()
	}
	return time.Now()
}

// stateFor — состояние соединения; новое классифицируется сразу.
func (a *Accountant) stateFor(k FlowKey) *flowState {
	if st, ok := a.flows[k]; ok {
		return st
	}
	if !k.Src.IsValid() || !k.Dst.IsValid() {
		return nil
	}
	if a.Ignore != nil && a.Ignore(k.Dst.Addr()) {
		return nil
	}
	if a.ClientOf == nil {
		return nil
	}
	c, ok := a.ClientOf(k.Src.Addr())
	if !ok || c.Config == "" {
		return nil
	}
	domain := ""
	if a.DomainOf != nil {
		domain = a.DomainOf(k)
	}
	st := &flowState{client: c, cats: a.rules.Classify(k.Dst.Addr(), domain)}
	a.flows[k] = st
	return st
}

func (a *Accountant) addLocked(st *flowState, orig, reply uint64, month string) {
	dOut, dIn := orig, reply
	if orig >= st.orig {
		dOut = orig - st.orig
	}
	if reply >= st.reply {
		dIn = reply - st.reply
	}
	st.orig, st.reply = orig, reply
	if dOut == 0 && dIn == 0 {
		return
	}
	if a.netType[st.client.Device] != NetCell {
		return
	}
	for _, m := range Methods {
		k := BucketKey{Config: st.client.Config, Month: month, Method: m, Category: st.cats[m]}
		b := a.pending[k]
		if b == nil {
			b = &Bytes{}
			a.pending[k] = b
		}
		b.In += dIn
		b.Out += dOut
	}
}

// Observe — дамп conntrack. full — это полный дамп: соединения, которых в нём
// нет, закрыты (их хвост пришёл событием Destroyed или потерян) и забываются.
func (a *Accountant) Observe(samples []FlowSample, full bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.gen++
	month := MonthKey(a.now(), a.rules.Loc)
	for _, s := range samples {
		st := a.stateFor(s.Key)
		if st == nil {
			continue
		}
		st.seen = a.gen
		a.addLocked(st, s.Orig, s.Reply, month)
	}
	if full {
		for k, st := range a.flows {
			if st.seen != a.gen {
				delete(a.flows, k)
			}
		}
	}
}

// Destroyed — соединение закрыто, s — его итоговые счётчики.
func (a *Accountant) Destroyed(s FlowSample) {
	a.mu.Lock()
	defer a.mu.Unlock()
	st := a.stateFor(s.Key)
	if st == nil {
		return
	}
	a.addLocked(st, s.Orig, s.Reply, MonthKey(a.now(), a.rules.Loc))
	delete(a.flows, s.Key)
}

// Drain отдаёт накопленные приращения и обнуляет их.
func (a *Accountant) Drain() map[BucketKey]Bytes {
	a.mu.Lock()
	defer a.mu.Unlock()
	out := make(map[BucketKey]Bytes, len(a.pending))
	for k, b := range a.pending {
		out[k] = *b
	}
	a.pending = make(map[BucketKey]*Bytes)
	return out
}

// FlowCount — соединений в учёте (для журнала).
func (a *Accountant) FlowCount() int {
	a.mu.Lock()
	defer a.mu.Unlock()
	return len(a.flows)
}
