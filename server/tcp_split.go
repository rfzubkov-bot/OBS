package main

// Разрыв TCP на сервере (2.2.3, идея из csqtt). TCP, который приходит от
// клиентов через wg/raw-интерфейс, iptables TPROXY отдаёт в этот прозрачный
// прокси, а прокси сам соединяется с сайтом. Тогда отрезок сервер → телефон
// отправляет сервер с BBR и терпимостью к перемешиванию пакетов, а не сайт
// (обычно CUBIC), который принимает потери и перемешивание в потоках VK за
// перегрузку и резко тормозит. QUIC (UDP 443) сервер отклоняет (2.2.54): он идёт
// мимо прокси, а приложения после отказа переходят на TCP. Прочий UDP не трогаем.
//
// Выключить: файл <config-dir>/tcp_split_off или флаг -tcp-split=false.
// Клиенты с WARP соединяются с сайтами через WARP, как и раньше (адрес WARP
// как исходный — правило warpSelfPref направляет его в таблицу WARP).

import (
	"context"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const (
	splitDialTimeout   = 10 * time.Second
	splitKeepAlive     = 30 * time.Second
	splitMaxPerClient  = 1024
	splitMaxTotal      = 8192
	splitBufBytes      = 32 * 1024
	splitStatsInterval = 10 * time.Minute
)

// Метка и таблица маршрутов: свои у каждой установки (instance.go).
func splitMark() string {
	if nftPrefix == "obs" {
		return "0x2411"
	}
	return "0x2410"
}
func splitTable() string {
	if nftPrefix == "obs" {
		return "2411"
	}
	return "2410"
}

// splitRulePref — правило fwmark должно стоять РАНЬШЕ правил WARP (2406–2409):
// иначе пакет клиента с WARP («from 10.x lookup WARP») уходит в WARP мимо
// прокси и соединение висит (журнал 11.12, 2.2.3). Правило задевает только
// помеченные TPROXY пакеты, поэтому первым ставить его безопасно.
func splitRulePref() string {
	if nftPrefix == "obs" {
		return "2401"
	}
	return "2400"
}

type tcpSplit struct {
	ln       net.Listener
	port     int
	mu       sync.Mutex
	perIP    map[string]int
	total    atomic.Int64
	accepted atomic.Int64
	dialFail atomic.Int64
	refused  atomic.Int64
	bufPool  sync.Pool
}

var activeSplit atomic.Pointer[tcpSplit]

func tcpSplitDisabled(configDir string) bool {
	_, err := os.Stat(filepath.Join(configDir, "tcp_split_off"))
	return err == nil
}

// startTCPSplit поднимает прозрачный прокси и правила. Ошибка — работаем как
// раньше (TCP насквозь), с записью в журнал.
func startTCPSplit(ctx context.Context) {
	if !commandExists("iptables") {
		log.Println("[TCP] Разрыв TCP выключен: нет iptables")
		return
	}
	lc := net.ListenConfig{Control: func(_, _ string, c syscall.RawConn) error {
		var serr error
		if err := c.Control(func(fd uintptr) {
			serr = syscall.SetsockoptInt(int(fd), syscall.SOL_IP, syscall.IP_TRANSPARENT, 1)
		}); err != nil {
			return err
		}
		return serr
	}}
	ln, err := lc.Listen(ctx, "tcp4", "0.0.0.0:0")
	if err != nil {
		log.Printf("[TCP] Разрыв TCP выключен: прозрачный сокет: %v", err)
		return
	}
	s := &tcpSplit{ln: ln, port: ln.Addr().(*net.TCPAddr).Port, perIP: map[string]int{}}
	s.bufPool.New = func() any { b := make([]byte, splitBufBytes); return &b }
	tcpSplitRules(false, 0) // остатки прошлого запуска
	if err := tcpSplitRules(true, s.port); err != nil {
		tcpSplitRules(false, s.port)
		ln.Close()
		log.Printf("[TCP] Разрыв TCP выключен: правила TPROXY: %v", err)
		return
	}
	tcpSplitSysctl()
	activeSplit.Store(s)
	log.Printf("[TCP] Разрыв TCP включён: TCP клиентов принимает сервер (порт %d, BBR до телефона)", s.port)
	go s.acceptLoop(ctx)
	go s.statsLoop(ctx)
	go s.watchdog(ctx)
	go func() {
		<-ctx.Done()
		stopTCPSplit()
	}()
}

func stopTCPSplit() {
	s := activeSplit.Swap(nil)
	if s == nil {
		return
	}
	s.ln.Close()
	tcpSplitRules(false, s.port)
}

// tcpSplitRules добавляет (add) или убирает правила TPROXY и маршрут local.
// port 0 при удалении — убрать по комментарию любые наши правила.
func tcpSplitRules(add bool, port int) error {
	comment := iptComment + "_TCPSPLIT"
	if !add {
		// Удаляем все наши правила (mangle PREROUTING, filter INPUT и FORWARD) по комментарию.
		for _, tc := range [][2]string{{"mangle", "PREROUTING"}, {"filter", "INPUT"}, {"filter", "FORWARD"}} {
			out, _ := exec.Command("iptables", "-t", tc[0], "-S", tc[1]).Output()
			for _, line := range strings.Split(string(out), "\n") {
				if !strings.Contains(line, comment) || !strings.HasPrefix(line, "-A ") {
					continue
				}
				args := append([]string{"-t", tc[0], "-D"}, splitArgs(strings.TrimPrefix(line, "-A "))...)
				exec.Command("iptables", args...).Run()
			}
		}
		for exec.Command("ip", "rule", "del", "fwmark", splitMark(), "lookup", splitTable()).Run() == nil {
		}
		for exec.Command("ip", "rule", "del", "fwmark", splitMark()+"/"+splitMark(), "lookup", splitTable()).Run() == nil {
		}
		exec.Command("ip", "route", "flush", "table", splitTable()).Run()
		return nil
	}
	if out, err := exec.Command("ip", "route", "replace", "local", "0.0.0.0/0", "dev", "lo", "table", splitTable()).CombinedOutput(); err != nil {
		return fmt.Errorf("ip route: %v %s", err, strings.TrimSpace(string(out)))
	}
	if out, err := exec.Command("ip", "rule", "add", "fwmark", splitMark()+"/"+splitMark(), "lookup", splitTable(), "pref", splitRulePref()).CombinedOutput(); err != nil {
		return fmt.Errorf("ip rule: %v %s", err, strings.TrimSpace(string(out)))
	}
	for _, iface := range []string{wgIfaceName, rawIfaceName} {
		// Перехваченный TCP идёт в INPUT: при ufw/запрете по умолчанию его надо пустить.
		if out, err := exec.Command("iptables", "-I", "INPUT", "1", "-i", iface, "-p", "tcp",
			"-m", "mark", "--mark", splitMark()+"/"+splitMark(),
			"-m", "comment", "--comment", comment, "-j", "ACCEPT").CombinedOutput(); err != nil {
			return fmt.Errorf("iptables INPUT (%s): %v %s", iface, err, strings.TrimSpace(string(out)))
		}
		args := []string{"-t", "mangle", "-A", "PREROUTING", "-i", iface, "-p", "tcp",
			"-m", "addrtype", "!", "--dst-type", "LOCAL",
			"-m", "comment", "--comment", comment,
			"-j", "TPROXY", "--on-port", strconv.Itoa(port), "--tproxy-mark", splitMark() + "/" + splitMark()}
		if out, err := exec.Command("iptables", args...).CombinedOutput(); err != nil {
			return fmt.Errorf("iptables TPROXY (%s): %v %s", iface, err, strings.TrimSpace(string(out)))
		}
	}
	rejectQUIC()
	return nil
}

// quicLongHeader — u32: первые два бита UDP-данных «11», то есть начало QUIC.
// STUN и RTP звонков на порту 443 под него не попадают.
var quicLongHeader = []string{"-m", "u32", "--u32", "0>>22&0x3C@8>>30=3"}

// quicRejectArgs — strict: только QUIC; иначе весь UDP 443 (ядро без u32).
func quicRejectArgs(iface string, strict bool) []string {
	args := []string{"FORWARD", "-i", iface, "-p", "udp", "--dport", "443"}
	if strict {
		args = append(args, quicLongHeader...)
	}
	return append(args, "-m", "comment", "--comment", iptComment+"_TCPSPLIT",
		"-j", "REJECT", "--reject-with", "icmp-port-unreachable")
}

// rejectQUIC ставит отказ QUIC первым в FORWARD; повторный вызов поднимает его
// обратно наверх (WARP вставляет свои ACCEPT в начало). Не вышло — QUIC идёт как раньше.
func rejectQUIC() {
	for _, iface := range []string{wgIfaceName, rawIfaceName} {
		for _, strict := range []bool{true, false} {
			args := quicRejectArgs(iface, strict)
			for exec.Command("iptables", append([]string{"-D"}, args...)...).Run() == nil {
			}
		}
		out, err := exec.Command("iptables", append([]string{"-I"}, quicRejectArgs(iface, true)...)...).CombinedOutput()
		if err != nil {
			out, err = exec.Command("iptables", append([]string{"-I"}, quicRejectArgs(iface, false)...)...).CombinedOutput()
		}
		if err != nil {
			log.Printf("[TCP] QUIC не отклоняется (%s): %v %s", iface, err, strings.TrimSpace(string(out)))
		}
	}
}

// splitArgs разбивает строку iptables -S, учитывая кавычки в комментарии.
func splitArgs(s string) []string {
	var out []string
	var cur strings.Builder
	quoted := false
	for _, r := range s {
		switch {
		case r == '"':
			quoted = !quoted
		case r == ' ' && !quoted:
			if cur.Len() > 0 {
				out = append(out, cur.String())
				cur.Reset()
			}
		default:
			cur.WriteRune(r)
		}
	}
	if cur.Len() > 0 {
		out = append(out, cur.String())
	}
	return out
}

// tcpSplitSysctl — отрезок сервер → телефон идёт через потоки VK с
// перемешиванием пакетов: терпим его и не начинаем заново после паузы.
func tcpSplitSysctl() {
	for _, kv := range []string{
		"net.ipv4.tcp_reordering=15",
		"net.ipv4.tcp_slow_start_after_idle=0",
		"net.ipv4.tcp_fastopen=3",
		"net.ipv4.tcp_sack=1",
		"net.ipv4.tcp_dsack=1",
		// Отказ QUIC — это ICMP: по умолчанию один в секунду на телефон, остальные
		// соединения ждали бы таймаута вместо перехода на TCP.
		"net.ipv4.icmp_ratelimit=50",
	} {
		runCmdSilent("sysctl", "-w", kv)
	}
}

// clientSubnet — пакет от клиента туннеля (wg или raw), а не снаружи на порт прокси.
func clientSubnet(ip net.IP) bool {
	s := ip.String()
	return strings.HasPrefix(s, subnetWG+".") || strings.HasPrefix(s, subnetRaw+".")
}

func (s *tcpSplit) acceptLoop(ctx context.Context) {
	for {
		c, err := s.ln.Accept()
		if err != nil {
			if ctx.Err() != nil || activeSplit.Load() != s {
				return
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}
		go s.handle(ctx, c.(*net.TCPConn))
	}
}

func (s *tcpSplit) acquire(ip string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.total.Load() >= splitMaxTotal || s.perIP[ip] >= splitMaxPerClient {
		return false
	}
	s.perIP[ip]++
	s.total.Add(1)
	return true
}

func (s *tcpSplit) release(ip string) {
	s.mu.Lock()
	if s.perIP[ip]--; s.perIP[ip] <= 0 {
		delete(s.perIP, ip)
	}
	s.mu.Unlock()
	s.total.Add(-1)
}

func resetConn(c *net.TCPConn) {
	c.SetLinger(0) // RST: приложение на телефоне сразу видит отказ
	c.Close()
}

func (s *tcpSplit) handle(ctx context.Context, client *net.TCPConn) {
	src := client.RemoteAddr().(*net.TCPAddr)
	dst := client.LocalAddr().(*net.TCPAddr) // TPROXY: исходный адрес назначения
	if !clientSubnet(src.IP) {
		client.Close() // кто-то снаружи стучится прямо в порт прокси
		return
	}
	ip := src.IP.String()
	if !s.acquire(ip) {
		s.refused.Add(1)
		resetConn(client)
		return
	}
	defer s.release(ip)
	s.accepted.Add(1)

	d := net.Dialer{Timeout: splitDialTimeout, KeepAlive: splitKeepAlive}
	if wa := warpSourceFor(ip); wa != nil {
		d.LocalAddr = &net.TCPAddr{IP: wa}
	}
	dctx, cancel := context.WithTimeout(ctx, splitDialTimeout)
	up, err := d.DialContext(dctx, "tcp4", dst.String())
	cancel()
	if err != nil {
		s.dialFail.Add(1)
		resetConn(client)
		return
	}
	server := up.(*net.TCPConn)
	client.SetKeepAlive(true)
	client.SetKeepAlivePeriod(splitKeepAlive)
	client.SetNoDelay(true)

	var wg sync.WaitGroup
	wg.Add(2)
	pipe := func(dst, src *net.TCPConn) {
		defer wg.Done()
		bp := s.bufPool.Get().(*[]byte)
		_, err := io.CopyBuffer(dst, src, *bp)
		s.bufPool.Put(bp)
		if err != nil {
			// Обрыв с одной стороны — рвём обе, иначе вторая висит.
			dst.SetLinger(0)
			dst.Close()
			src.Close()
			return
		}
		dst.CloseWrite() // EOF передаём дальше, вторая сторона ещё может отвечать
	}
	go pipe(server, client)
	go pipe(client, server)
	wg.Wait()
	client.Close()
	server.Close()
}

// warpSourceFor — адрес WARP, если клиент с этим IP выходит в интернет через WARP.
func warpSourceFor(clientIP string) net.IP {
	warp.mu.Lock()
	defer warp.mu.Unlock()
	if !warp.running {
		return nil
	}
	if _, ok := warp.applied[clientIP]; !ok {
		return nil
	}
	return net.ParseIP(strings.Split(warp.cfg.AddressV4, "/")[0]).To4()
}

func (s *tcpSplit) statsLoop(ctx context.Context) {
	t := time.NewTicker(splitStatsInterval)
	defer t.Stop()
	var lastAcc, lastFail, lastRef int64
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		if activeSplit.Load() != s {
			return
		}
		acc, fail, ref := s.accepted.Load(), s.dialFail.Load(), s.refused.Load()
		if acc == lastAcc && fail == lastFail && ref == lastRef {
			continue
		}
		log.Printf("[TCP] Разрыв TCP: сейчас %d соединений, за 10 мин принято %d, сайт не ответил %d, сверх лимита %d",
			s.total.Load(), acc-lastAcc, fail-lastFail, ref-lastRef)
		lastAcc, lastFail, lastRef = acc, fail, ref
	}
}

// interceptedPackets — сколько пакетов поймали наши правила TPROXY (счётчики iptables).
func interceptedPackets() int64 {
	out, err := exec.Command("iptables", "-t", "mangle", "-L", "PREROUTING", "-v", "-n", "-x").Output()
	if err != nil {
		return -1
	}
	var n int64
	for _, line := range strings.Split(string(out), "\n") {
		if !strings.Contains(line, iptComment+"_TCPSPLIT") {
			continue
		}
		if f := strings.Fields(line); len(f) > 0 {
			if v, err := strconv.ParseInt(f[0], 10, 64); err == nil {
				n += v
			}
		}
	}
	return n
}

// splitBroken — правила ловят TCP клиентов, а прокси не принял ни одного соединения.
func splitBroken(intercepted, accepted int64) bool { return intercepted >= 30 && accepted == 0 }

// watchdog выключает разрыв TCP, если перехваченный TCP не доходит до прокси
// (маршрутизация сервера устроена иначе): лучше прежний путь, чем пустой туннель.
func (s *tcpSplit) watchdog(ctx context.Context) {
	t := time.NewTicker(20 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		if activeSplit.Load() != s {
			return
		}
		if s.accepted.Load() > 0 {
			return // работает — дальше не проверяем
		}
		if n := interceptedPackets(); splitBroken(n, s.accepted.Load()) {
			log.Printf("[TCP] Разрыв TCP не работает на этом сервере: правила поймали %d пакетов, прокси не получил ни одного соединения — выключаю, TCP идёт как раньше", n)
			stopTCPSplit()
			return
		}
	}
}
