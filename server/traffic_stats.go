package main

// Статистика «Россия / зарубеж» по каждому ключу, только мобильный интернет
// (2.2.18). Ядро уже считает байты каждого соединения (conntrack с
// nf_conntrack_acct) — демон раз в минуту снимает приращения и по событиям
// закрытия забирает хвост коротких соединений; путь пакетов не трогается.
// Домены — из ответов DNS клиентам и SNI начала TLS / QUIC: ядро копирует в
// NFLOG только первые пакеты соединения. Домены — только в памяти.
// Логика и тесты — в пакете trafficstats.
//
// Выключить: файл <config-dir>/traffic_stats_off.

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	nflog "github.com/florianl/go-nflog/v2"
	"github.com/ti-mo/conntrack"
	"github.com/ti-mo/netfilter"

	ts "wg-turn-client/trafficstats"
)

const (
	statsTick     = time.Minute
	statsDBName   = "traffic_stats.db"
	statsOffFile  = "traffic_stats_off"
	statsSnapLen  = 2048
	statsEventBuf = 4096
)

type netSwitch struct {
	device string
	t      ts.NetType
}

type trafficStatsDaemon struct {
	store      *ts.Store
	acct       *ts.Accountant
	domains    *ts.DomainTracker
	dump       *conntrack.Conn
	clientNets []netip.Prefix
	group      uint16

	clients  atomic.Pointer[map[netip.Addr]ts.Client]
	local    atomic.Pointer[map[netip.Addr]struct{}]
	updated  atomic.Int64
	switches chan netSwitch
	version  int64

	mu          sync.Mutex // снятие дампа и запись — по одному
	lostEvents  atomic.Int64
	labelsAt    time.Time
	lastSummary time.Time
}

var trafficStats atomic.Pointer[trafficStatsDaemon]

func statsDBPath(configDir string) string { return filepath.Join(configDir, statsDBName) }

// statsNflogGroup — своя группа NFLOG у каждой установки (instance.go).
func statsNflogGroup() uint16 {
	if instanceName == "" || instanceName == "wdtt" {
		return 2407
	}
	return 2417
}

func tunnelClientNets() []netip.Prefix {
	var out []netip.Prefix
	for _, c := range []string{wgServerCIDR, rawServerCIDR} {
		if p, err := netip.ParsePrefix(c); err == nil {
			out = append(out, p.Masked())
		}
	}
	return out
}

func inNets(nets []netip.Prefix, a netip.Addr) bool {
	a = a.Unmap()
	for _, p := range nets {
		if p.Contains(a) {
			return true
		}
	}
	return false
}

func startTrafficStats(ctx context.Context, configDir string) {
	if _, err := os.Stat(filepath.Join(configDir, statsOffFile)); err == nil {
		log.Println("[СТАТИСТИКА] Выключена файлом " + statsOffFile)
		return
	}
	store, err := ts.OpenStore(statsDBPath(configDir))
	if err != nil {
		log.Printf("[СТАТИСТИКА] База не открылась: %v", err)
		return
	}
	rules, err := store.LoadRules()
	if err != nil {
		log.Printf("[СТАТИСТИКА] Правила не загрузились: %v", err)
		store.Close()
		return
	}
	for _, m := range []string{"nf_conntrack", "nf_conntrack_netlink", "nfnetlink_log", "xt_connbytes", "xt_NFLOG"} {
		_ = exec.Command("modprobe", m).Run()
	}
	writeSysctl("/proc/sys/net/netfilter/nf_conntrack_acct", "1")
	writeSysctl("/proc/sys/net/netfilter/nf_conntrack_events", "1")
	dump, err := conntrack.Dial(nil)
	if err != nil {
		log.Printf("[СТАТИСТИКА] conntrack недоступен: %v", err)
		store.Close()
		return
	}
	d := &trafficStatsDaemon{
		store:      store,
		dump:       dump,
		clientNets: tunnelClientNets(),
		group:      statsNflogGroup(),
		switches:   make(chan netSwitch, 256),
		version:    store.RulesVersion(),
	}
	d.acct = ts.NewAccountant(rules)
	d.domains = ts.NewDomainTracker(func(a netip.Addr) bool { return inNets(d.clientNets, a) })
	d.acct.ClientOf = d.clientOf
	d.acct.DomainOf = d.domains.Lookup
	d.acct.Ignore = d.ignoreDst
	d.refreshClients()
	d.refreshLocal()
	trafficStats.Store(d)

	statsNflogRules(true, d.group, d.clientNets)
	go d.nflogLoop(ctx)
	go d.eventsLoop(ctx)
	go d.ripeLoop(ctx)
	go d.loop(ctx)
	log.Printf("[СТАТИСТИКА] Учёт трафика Россия / зарубеж включён (основной способ: %s, пояс %s, диапазонов РФ %d)",
		rules.Primary, rules.Loc, rules.RangeCount())
}

// clientOf — ключ и устройство по адресу в туннеле.
func (d *trafficStatsDaemon) clientOf(ip netip.Addr) (ts.Client, bool) {
	m := d.clients.Load()
	if m == nil {
		return ts.Client{}, false
	}
	c, ok := (*m)[ip.Unmap()]
	return c, ok
}

func (d *trafficStatsDaemon) ignoreDst(dst netip.Addr) bool {
	dst = dst.Unmap()
	if inNets(d.clientNets, dst) || dst.IsLoopback() || dst.IsMulticast() || dst.IsLinkLocalUnicast() {
		return true
	}
	if m := d.local.Load(); m != nil {
		if _, ok := (*m)[dst]; ok {
			return true
		}
	}
	return false
}

// refreshClients пересобирает «адрес в туннеле → ключ, устройство» из базы.
func (d *trafficStatsDaemon) refreshClients() {
	m := make(map[netip.Addr]ts.Client)
	dbMutex.Lock()
	mainID := ""
	if db.MainPassword != "" {
		mainID = wrapKeyID(db.MainPassword)
	}
	for devID, dev := range db.Devices {
		if dev == nil {
			continue
		}
		owner := dev.OwnerID
		if owner == "" {
			owner = dev.RawOwnerID
		}
		if owner == "" {
			// Старые записи без владельца: ищем ключ, к которому привязано устройство.
			if entry := generatedOwnerEntryLocked(dev, devID); entry != nil {
				for password, e := range db.Passwords {
					if e == entry {
						owner = wrapKeyID(password)
						break
					}
				}
			} else {
				owner = mainID
			}
		}
		if owner == "" {
			continue
		}
		for _, s := range []string{dev.IP, dev.RawIP} {
			s = strings.TrimSuffix(strings.TrimSpace(s), "/32")
			if a, err := netip.ParseAddr(s); err == nil {
				m[a] = ts.Client{Config: owner, Device: devID}
			}
		}
	}
	dbMutex.Unlock()
	d.clients.Store(&m)
}

// configLabels — понятные имена ключей для таблицы владельца.
func configLabels() map[string]string {
	out := map[string]string{}
	dbMutex.Lock()
	defer dbMutex.Unlock()
	if db.MainPassword != "" {
		out[wrapKeyID(db.MainPassword)] = "Владелец"
	}
	for password, e := range db.Passwords {
		if e == nil {
			continue
		}
		id := wrapKeyID(password)
		label := strings.TrimSpace(e.Label)
		if label == "" {
			label = "Ключ " + id[:6]
		}
		out[id] = label
	}
	return out
}

func (d *trafficStatsDaemon) refreshLocal() {
	m := make(map[netip.Addr]struct{})
	if addrs, err := net.InterfaceAddrs(); err == nil {
		for _, a := range addrs {
			if n, ok := a.(*net.IPNet); ok {
				if ip, ok := netip.AddrFromSlice(n.IP); ok {
					m[ip.Unmap()] = struct{}{}
				}
			}
		}
	}
	d.local.Store(&m)
}

func (d *trafficStatsDaemon) sample(f *conntrack.Flow) (ts.FlowSample, bool) {
	src := f.TupleOrig.IP.SourceAddress.Unmap()
	if !inNets(d.clientNets, src) {
		return ts.FlowSample{}, false
	}
	return ts.FlowSample{
		Key: ts.FlowKey{
			ID:    f.ID,
			Proto: f.TupleOrig.Proto.Protocol,
			Src:   netip.AddrPortFrom(src, f.TupleOrig.Proto.SourcePort),
			Dst:   netip.AddrPortFrom(f.TupleOrig.IP.DestinationAddress.Unmap(), f.TupleOrig.Proto.DestinationPort),
		},
		Orig:  f.CountersOrig.Bytes,
		Reply: f.CountersReply.Bytes,
	}, true
}

// observe — полный дамп conntrack в учёт.
func (d *trafficStatsDaemon) observe() error {
	flows, err := d.dump.Dump(nil)
	if err != nil {
		return err
	}
	samples := make([]ts.FlowSample, 0, len(flows)/2)
	for i := range flows {
		if s, ok := d.sample(&flows[i]); ok {
			samples = append(samples, s)
		}
	}
	d.acct.Observe(samples, true)
	return nil
}

// flush — дамп и запись приращений в базу.
func (d *trafficStatsDaemon) flush(now time.Time) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if err := d.observe(); err != nil {
		log.Printf("[СТАТИСТИКА] Дамп conntrack: %v", err)
	}
	if err := d.store.AddBuckets(d.acct.Drain(), now); err != nil {
		log.Printf("[СТАТИСТИКА] Запись в базу: %v", err)
		return
	}
	d.updated.Store(now.Unix())
}

func (d *trafficStatsDaemon) applySwitches(first netSwitch) {
	batch := []netSwitch{first}
	for more := true; more; {
		select {
		case s := <-d.switches:
			batch = append(batch, s)
		default:
			more = false
		}
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	// Сначала накопленное — на старый тип сети, потом переключение.
	if err := d.observe(); err != nil {
		log.Printf("[СТАТИСТИКА] Дамп при смене сети: %v", err)
	}
	for _, s := range batch {
		d.acct.SetNetType(s.device, s.t)
	}
}

func (d *trafficStatsDaemon) reloadRulesIfChanged() {
	v := d.store.RulesVersion()
	if v == d.version {
		return
	}
	r, err := d.store.LoadRules()
	if err != nil {
		log.Printf("[СТАТИСТИКА] Правила: %v", err)
		return
	}
	d.version = v
	d.acct.SetRules(r)
	log.Printf("[СТАТИСТИКА] Правила обновлены: основной способ %s, пояс %s, диапазонов РФ %d", r.Primary, r.Loc, r.RangeCount())
}

func (d *trafficStatsDaemon) loop(ctx context.Context) {
	tick := time.NewTicker(statsTick)
	defer tick.Stop()
	// Последнее снятие месяца — за секунду до 00:00 1-го числа, чтобы всё
	// накопленное до полуночи ушло в старый месяц.
	monthTimer := time.NewTimer(time.Until(d.monthEdge()))
	defer monthTimer.Stop()
	for {
		select {
		case <-ctx.Done():
			d.flush(time.Now())
			statsNflogRules(false, d.group, d.clientNets)
			d.dump.Close()
			d.store.Close()
			return
		case s := <-d.switches:
			d.applySwitches(s)
		case <-monthTimer.C:
			d.flush(time.Now())
			time.Sleep(2 * time.Second)
			d.rollover(time.Now())
			log.Println("[СТАТИСТИКА] Месяц закрыт, начинается новый")
			monthTimer.Reset(time.Until(d.monthEdge()))
		case now := <-tick.C:
			d.reloadRulesIfChanged()
			d.refreshClients()
			d.flush(now)
			d.rollover(now) // сервер мог быть выключен в полночь
			d.domains.Prune()
			if now.Sub(d.labelsAt) > 10*time.Minute {
				d.labelsAt = now
				d.refreshLocal()
				_ = d.store.SetConfigLabels(configLabels())
			}
			if now.Sub(d.lastSummary) > time.Hour {
				d.lastSummary = now
				dn, sni := d.domains.Sizes()
				log.Printf("[СТАТИСТИКА] Соединений в учёте %d, адресов из DNS %d, SNI %d, потеряно событий %d",
					d.acct.FlowCount(), dn, sni, d.lostEvents.Load())
			}
		}
	}
}

// rollover — автосброс периодов 1-го числа (если включён).
func (d *trafficStatsDaemon) rollover(now time.Time) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if n, err := d.store.Rollover(now); err != nil {
		log.Printf("[СТАТИСТИКА] Автосброс: %v", err)
	} else if n > 0 {
		log.Printf("[СТАТИСТИКА] Автосброс 1-го числа: новый период у %d ключей", n)
	}
}

func (d *trafficStatsDaemon) monthEdge() time.Time {
	return ts.NextMonthStart(time.Now(), d.acct.Rules().Loc).Add(-time.Second)
}

// eventsLoop — закрытые соединения с итоговыми счётчиками.
func (d *trafficStatsDaemon) eventsLoop(ctx context.Context) {
	for ctx.Err() == nil {
		c, err := conntrack.Dial(nil)
		if err != nil {
			log.Printf("[СТАТИСТИКА] События conntrack: %v", err)
			sleepCtx(ctx, time.Minute)
			continue
		}
		_ = c.SetReadBuffer(8 << 20)
		evCh := make(chan conntrack.Event, statsEventBuf)
		errCh, err := c.Listen(evCh, 2, []netfilter.NetlinkGroup{netfilter.GroupCTDestroy})
		if err != nil {
			log.Printf("[СТАТИСТИКА] Подписка на события conntrack: %v", err)
			c.Close()
			sleepCtx(ctx, time.Minute)
			continue
		}
	recv:
		for {
			select {
			case <-ctx.Done():
				break recv
			case err := <-errCh:
				// Переполнение буфера: часть хвостов коротких соединений потеряна.
				d.lostEvents.Add(1)
				if err != nil && !strings.Contains(err.Error(), "no buffer space") {
					log.Printf("[СТАТИСТИКА] События conntrack: %v", err)
				}
				break recv
			case ev := <-evCh:
				if ev.Type != conntrack.EventDestroy || ev.Flow == nil {
					continue
				}
				if s, ok := d.sample(ev.Flow); ok {
					d.acct.Destroyed(s)
				}
			}
		}
		c.Close()
	}
}

// nflogLoop — первые пакеты соединений и ответы DNS для доменов.
func (d *trafficStatsDaemon) nflogLoop(ctx context.Context) {
	for ctx.Err() == nil {
		nf, err := nflog.Open(&nflog.Config{Group: d.group, Copymode: nflog.CopyPacket, Bufsize: statsSnapLen})
		if err != nil {
			log.Printf("[СТАТИСТИКА] NFLOG: %v — домены не определяются, считаю по IP", err)
			sleepCtx(ctx, 5*time.Minute)
			continue
		}
		rctx, cancel := context.WithCancel(ctx)
		err = nf.RegisterWithErrorFunc(rctx, func(a nflog.Attribute) int {
			if a.Payload != nil {
				d.domains.HandlePacket(*a.Payload)
			}
			return 0
		}, func(err error) int {
			if opErr, ok := err.(interface{ Temporary() bool }); ok && opErr.Temporary() {
				return 0
			}
			cancel()
			return 1
		})
		if err != nil {
			log.Printf("[СТАТИСТИКА] NFLOG: %v", err)
			cancel()
			nf.Close()
			sleepCtx(ctx, time.Minute)
			continue
		}
		<-rctx.Done()
		nf.Close()
		cancel()
		sleepCtx(ctx, 5*time.Second)
	}
}

// ripeLoop — диапазоны РФ из RIPE раз в неделю.
func (d *trafficStatsDaemon) ripeLoop(ctx context.Context) {
	for {
		at, _ := d.store.Setting(ts.SettingRIPEAt)
		sec, _ := strconv.ParseInt(at, 10, 64)
		if d.store.RUNetCount() == 0 || time.Since(time.Unix(sec, 0)) > ts.RIPEMaxAge {
			if n, err := updateRussianNets(ctx, d.store); err != nil {
				log.Printf("[СТАТИСТИКА] Диапазоны РФ из RIPE не обновлены: %v", err)
			} else {
				log.Printf("[СТАТИСТИКА] Диапазоны РФ из RIPE обновлены: %d", n)
			}
		}
		if !sleepCtx(ctx, 6*time.Hour) {
			return
		}
	}
}

func updateRussianNets(ctx context.Context, store *ts.Store) (int, error) {
	nets, err := ts.FetchRussianNets(ctx)
	if err != nil {
		return 0, err
	}
	return len(nets), store.ReplaceRUNets(nets, time.Now())
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

// statsNflogRules — копии первых пакетов соединений клиентов и ответов DNS им в NFLOG.
// Правила не меняют судьбу пакета (NFLOG не завершает цепочку).
func statsNflogRules(add bool, group uint16, nets []netip.Prefix) {
	g := strconv.Itoa(int(group))
	snap := strconv.Itoa(statsSnapLen)
	comment := iptComment + "_STATS"
	if commandExists("iptables") {
		var rules [][]string
		for _, n := range nets {
			c := n.String()
			rules = append(rules,
				[]string{"PREROUTING", "-s", c, "-p", "tcp", "--dport", "443", "-m", "connbytes", "--connbytes", "3:8", "--connbytes-dir", "original", "--connbytes-mode", "packets"},
				[]string{"PREROUTING", "-s", c, "-p", "udp", "--dport", "443", "-m", "connbytes", "--connbytes", "1:4", "--connbytes-dir", "original", "--connbytes-mode", "packets"},
				[]string{"FORWARD", "-d", c, "-p", "udp", "--sport", "53"},
			)
		}
		tail := []string{"-m", "comment", "--comment", comment, "-j", "NFLOG", "--nflog-group", g, "--nflog-size", snap, "--nflog-threshold", "1"}
		for _, r := range rules {
			spec := append(append([]string{}, r[1:]...), tail...)
			for exec.Command("iptables", append([]string{"-t", "mangle", "-D", r[0]}, spec...)...).Run() == nil {
			}
			if !add {
				continue
			}
			if exec.Command("iptables", append([]string{"-t", "mangle", "-I", r[0], "1"}, spec...)...).Run() == nil {
				continue
			}
			// Старый iptables: --nflog-range вместо --nflog-size.
			old := append(append([]string{}, r[1:]...), "-m", "comment", "--comment", comment, "-j", "NFLOG", "--nflog-group", g, "--nflog-range", snap, "--nflog-threshold", "1")
			for exec.Command("iptables", append([]string{"-t", "mangle", "-D", r[0]}, old...)...).Run() == nil {
			}
			if out, err := exec.Command("iptables", append([]string{"-t", "mangle", "-I", r[0], "1"}, old...)...).CombinedOutput(); err != nil {
				log.Printf("[СТАТИСТИКА] iptables %s: %v %s", r[0], err, strings.TrimSpace(string(out)))
			}
		}
		return
	}
	if !commandExists("nft") {
		log.Println("[СТАТИСТИКА] Нет iptables/nft — домены не определяются, считаю по IP")
		return
	}
	table := nftPrefix + "stats"
	_ = exec.Command("nft", "delete", "table", "inet", table).Run()
	if !add {
		return
	}
	var set []string
	for _, n := range nets {
		set = append(set, n.String())
	}
	s := "{ " + strings.Join(set, ", ") + " }"
	script := fmt.Sprintf(`table inet %[1]s {
	chain pre { type filter hook prerouting priority -151; policy accept;
		ip saddr %[2]s tcp dport 443 ct original packets 3-8 log group %[3]s snaplen %[4]s
		ip saddr %[2]s udp dport 443 ct original packets 1-4 log group %[3]s snaplen %[4]s
	}
	chain fwd { type filter hook forward priority -151; policy accept;
		ip daddr %[2]s udp sport 53 log group %[3]s snaplen %[4]s
	}
}`, table, s, g, snap)
	cmd := exec.Command("nft", "-f", "-")
	cmd.Stdin = strings.NewReader(script)
	if out, err := cmd.CombinedOutput(); err != nil {
		log.Printf("[СТАТИСТИКА] nft: %v %s", err, strings.TrimSpace(string(out)))
	}
}

// ── тип сети устройства ──

// helloNetType — поле net= из приветствия клиента (GETCONF / AUTH).
func helloNetType(parts []string) (ts.NetType, bool) {
	for _, p := range parts {
		if v, ok := strings.CutPrefix(strings.TrimSpace(p), "net="); ok {
			return ts.ParseNetType(v), true
		}
	}
	return ts.NetUnknown, false
}

// noteHelloNet — клиент прислал тип сети в рукопожатии.
func noteHelloNet(deviceID string, parts []string) {
	if t, ok := helloNetType(parts); ok {
		noteDeviceNet(deviceID, t)
	}
}

// noteDeviceNet — новый тип сети: накопленное — на старый тип, затем смена.
func noteDeviceNet(deviceID string, t ts.NetType) {
	d := trafficStats.Load()
	if d == nil || deviceID == "" || deviceID == "unknown" || d.acct.NetTypeOf(deviceID) == t {
		return
	}
	select {
	case d.switches <- netSwitch{deviceID, t}:
	default:
		d.acct.SetNetType(deviceID, t) // очередь полна — без снятия, лишь бы не потерять смену
	}
}

// ── HTTP: только изнутри туннеля ──

var monthRe = regexp.MustCompile(`^\d{4}-(0[1-9]|1[0-2])$`)

// tunnelRemote — запрос пришёл из туннеля: адрес клиента в туннеле.
func tunnelRemote(r *http.Request, d *trafficStatsDaemon) (netip.Addr, bool) {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return netip.Addr{}, false
	}
	a, err := netip.ParseAddr(host)
	if err != nil {
		return netip.Addr{}, false
	}
	a = a.Unmap()
	return a, inNets(d.clientNets, a)
}

func statsJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func splitView(month, method string, s ts.Split, updated int64) map[string]any {
	return map[string]any{
		"month": month, "method": method,
		"total": s.Total(), "ru": s.Russia(), "foreign": s.Foreign(),
		"ru_in": s.RussiaIn, "ru_out": s.RussiaOut, "foreign_in": s.ForeignIn, "foreign_out": s.ForeignOut,
		"updated": updated,
	}
}

func registerTrafficStatsRoutes(mux *http.ServeMux) {
	mux.HandleFunc("/stats/me", handleStatsMe)
	mux.HandleFunc("/stats/all", handleStatsAll)
	mux.HandleFunc("/session/network", handleSessionNetwork)
	mux.HandleFunc("/stats/reset", handleStatsReset)
	mux.HandleFunc("/stats/settings", handleStatsSettings)
}

// statsAdmin — изнутри туннеля и с токеном admin API.
func statsAdmin(w http.ResponseWriter, r *http.Request) (*trafficStatsDaemon, bool) {
	d := trafficStats.Load()
	if d == nil {
		statsJSON(w, http.StatusNotFound, map[string]string{"error": "stats_off"})
		return nil, false
	}
	if _, ok := tunnelRemote(r, d); !ok {
		statsJSON(w, http.StatusForbidden, map[string]string{"error": "tunnel_only"})
		return nil, false
	}
	if !adminAuthorized(r) {
		statsJSON(w, http.StatusUnauthorized, map[string]string{"error": "unauthorized"})
		return nil, false
	}
	return d, true
}

func periodView(p ts.ConfigPeriod, label string, primary string) map[string]any {
	methods := map[string]any{}
	for _, m := range ts.Methods {
		methods[m.String()] = splitView("", m.String(), p.Methods[m], p.Updated)
	}
	return map[string]any{"id": p.Config, "label": label, "start": p.Start, "end": p.End,
		"reason": p.Reason, "methods": methods, "updated": p.Updated}
}

// POST /stats/reset (config=<id> или all=1) — новый период; прошлый уходит в архив.
func handleStatsReset(w http.ResponseWriter, r *http.Request) {
	d, ok := statsAdmin(w, r)
	if !ok {
		return
	}
	if r.Method != http.MethodPost {
		statsJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "method"})
		return
	}
	config := strings.TrimSpace(r.FormValue("config"))
	if config == "" && r.FormValue("all") != "1" {
		statsJSON(w, http.StatusBadRequest, map[string]string{"error": "config_or_all"})
		return
	}
	now := time.Now()
	d.flush(now) // накопленное до сброса — в старый период
	d.mu.Lock()
	n, err := d.store.Reset(config, now, ts.ResetManual)
	d.mu.Unlock()
	if err != nil {
		statsJSON(w, http.StatusInternalServerError, map[string]string{"error": "db"})
		return
	}
	who := "у всех ключей"
	if config != "" {
		who = "у ключа " + config
	}
	log.Printf("[СТАТИСТИКА] Сброс вручную %s (%d)", who, n)
	statsJSON(w, http.StatusOK, map[string]any{"ok": true, "reset": n, "at": now.Unix()})
}

// POST /stats/settings (auto_reset=0|1) — автосброс 1-го числа для всех ключей.
func handleStatsSettings(w http.ResponseWriter, r *http.Request) {
	d, ok := statsAdmin(w, r)
	if !ok {
		return
	}
	if r.Method != http.MethodPost {
		statsJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "method"})
		return
	}
	if v := r.FormValue("auto_reset"); v == "0" || v == "1" {
		if err := d.store.SetAutoReset(v == "1"); err != nil {
			statsJSON(w, http.StatusInternalServerError, map[string]string{"error": "db"})
			return
		}
		log.Printf("[СТАТИСТИКА] Автосброс 1-го числа: %v", map[string]string{"0": "выключен", "1": "включён"}[v])
	}
	statsJSON(w, http.StatusOK, map[string]any{"ok": true, "auto_reset": d.store.AutoReset()})
}

// GET /stats/me[?month=YYYY-MM] — своя статистика по основному способу. Ключ
// определяется по адресу в туннеле: чужое получить нельзя.
func handleStatsMe(w http.ResponseWriter, r *http.Request) {
	d := trafficStats.Load()
	if d == nil {
		statsJSON(w, http.StatusNotFound, map[string]string{"error": "stats_off"})
		return
	}
	ip, ok := tunnelRemote(r, d)
	if !ok {
		statsJSON(w, http.StatusForbidden, map[string]string{"error": "tunnel_only"})
		return
	}
	c, ok := d.clientOf(ip)
	if !ok {
		d.refreshClients()
		if c, ok = d.clientOf(ip); !ok {
			statsJSON(w, http.StatusNotFound, map[string]string{"error": "unknown_client"})
			return
		}
	}
	rules := d.acct.Rules()
	month := r.URL.Query().Get("month")
	if !monthRe.MatchString(month) {
		month = ts.MonthKey(time.Now(), rules.Loc)
	}
	// 2.2.19: без ?month= — текущий период ключа (сбрасывается вручную и 1-го числа).
	var split ts.Split
	var updated, start int64
	if r.URL.Query().Get("month") != "" {
		one, err := d.store.ConfigOne(c.Config, month)
		if err != nil {
			statsJSON(w, http.StatusInternalServerError, map[string]string{"error": "db"})
			return
		}
		split, updated = one.Methods[rules.Primary], one.Updated
	} else {
		p, err := d.store.CurrentPeriod(c.Config)
		if err != nil {
			statsJSON(w, http.StatusInternalServerError, map[string]string{"error": "db"})
			return
		}
		split, updated, start = p.Methods[rules.Primary], p.Updated, p.Start
		if start == 0 {
			start = ts.MonthStart(time.Now(), rules.Loc).Unix()
		}
	}
	if updated == 0 {
		updated = d.updated.Load()
	}
	v := splitView(month, rules.Primary.String(), split, updated)
	v["period_start"] = start
	v["auto_reset"] = d.store.AutoReset()
	v["network"] = d.acct.NetTypeOf(c.Device).String()
	v["timezone"] = rules.Loc.String()
	if days, err := d.store.Days(c.Config, rules.Primary, time.Now().AddDate(0, 0, -30)); err == nil {
		v["days"] = days
	}
	statsJSON(w, http.StatusOK, v)
}

// GET /stats/all?month=YYYY-MM — все ключи, все способы. Изнутри туннеля и с
// токеном admin API (Authorization: Bearer).
func handleStatsAll(w http.ResponseWriter, r *http.Request) {
	d := trafficStats.Load()
	if d == nil {
		statsJSON(w, http.StatusNotFound, map[string]string{"error": "stats_off"})
		return
	}
	if _, ok := tunnelRemote(r, d); !ok {
		statsJSON(w, http.StatusForbidden, map[string]string{"error": "tunnel_only"})
		return
	}
	if !adminAuthorized(r) {
		statsJSON(w, http.StatusUnauthorized, map[string]string{"error": "unauthorized"})
		return
	}
	rules := d.acct.Rules()
	month := r.URL.Query().Get("month")
	if !monthRe.MatchString(month) {
		writeStatsPeriods(w, d, rules)
		return
	}
	list, err := d.store.Month(month)
	if err != nil {
		statsJSON(w, http.StatusInternalServerError, map[string]string{"error": "db"})
		return
	}
	labels := configLabels()
	configs := make([]map[string]any, 0, len(list))
	for _, cm := range list {
		label := labels[cm.Config]
		if label == "" {
			label = cm.Label
		}
		methods := map[string]any{}
		for _, m := range ts.Methods {
			methods[m.String()] = splitView(month, m.String(), cm.Methods[m], cm.Updated)
		}
		configs = append(configs, map[string]any{"id": cm.Config, "label": label, "methods": methods, "updated": cm.Updated})
	}
	months, _ := d.store.Months()
	statsJSON(w, http.StatusOK, map[string]any{
		"month": month, "months": months, "primary": rules.Primary.String(),
		"timezone": rules.Loc.String(), "updated": d.updated.Load(), "configs": configs,
	})
}

// POST /session/network (net=cell|wifi|other) — тип сети телефона; устройство —
// по адресу в туннеле.
func handleSessionNetwork(w http.ResponseWriter, r *http.Request) {
	d := trafficStats.Load()
	if d == nil {
		statsJSON(w, http.StatusOK, map[string]any{"ok": false})
		return
	}
	if r.Method != http.MethodPost {
		statsJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "method"})
		return
	}
	ip, ok := tunnelRemote(r, d)
	if !ok {
		statsJSON(w, http.StatusForbidden, map[string]string{"error": "tunnel_only"})
		return
	}
	c, ok := d.clientOf(ip)
	if !ok {
		d.refreshClients()
		if c, ok = d.clientOf(ip); !ok {
			statsJSON(w, http.StatusNotFound, map[string]string{"error": "unknown_client"})
			return
		}
	}
	if r.FormValue("net") != "" {
		noteDeviceNet(c.Device, ts.ParseNetType(r.FormValue("net")))
	}
	noteDeviceLive(c.Device, r)
	statsJSON(w, http.StatusOK, map[string]any{"ok": true})
}

// Текущие периоды всех ключей (и ключей без трафика) и архив закрытых периодов.
func writeStatsPeriods(w http.ResponseWriter, d *trafficStatsDaemon, rules *ts.Rules) {
	cur, err := d.store.CurrentPeriods()
	if err != nil {
		statsJSON(w, http.StatusInternalServerError, map[string]string{"error": "db"})
		return
	}
	hist, _ := d.store.History("", 120)
	labels := configLabels()
	label := func(id, stored string) string {
		if l := labels[id]; l != "" {
			return l
		}
		if stored != "" {
			return stored
		}
		return "Ключ " + id[:min(6, len(id))]
	}
	seen := map[string]bool{}
	configs := make([]map[string]any, 0, len(cur)+len(labels))
	for _, p := range cur {
		seen[p.Config] = true
		configs = append(configs, periodView(p, label(p.Config, p.Label), rules.Primary.String()))
	}
	monthStart := ts.MonthStart(time.Now(), rules.Loc).Unix()
	for id := range labels {
		if !seen[id] {
			configs = append(configs, periodView(ts.ConfigPeriod{Config: id, Start: monthStart}, label(id, ""), rules.Primary.String()))
		}
	}
	sort.SliceStable(configs, func(i, j int) bool {
		return strings.ToLower(configs[i]["label"].(string)) < strings.ToLower(configs[j]["label"].(string))
	})
	history := make([]map[string]any, 0, len(hist))
	for _, p := range hist {
		history = append(history, periodView(p, label(p.Config, p.Label), rules.Primary.String()))
	}
	months, _ := d.store.Months()
	statsJSON(w, http.StatusOK, map[string]any{
		"view": "periods", "month": ts.MonthKey(time.Now(), rules.Loc), "months": months,
		"primary": rules.Primary.String(), "timezone": rules.Loc.String(), "auto_reset": d.store.AutoReset(),
		"updated": d.updated.Load(), "configs": configs, "history": history,
	})
}
