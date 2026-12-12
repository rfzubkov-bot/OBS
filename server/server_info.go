package main

import (
	"net/http"
	"os"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"
)

// GET /admin/server — данные сервера для вкладки «Сервер» в приложении:
// система, нагрузка, память, диск, аптайм, трафик, подключения, порты.
// Всё читается из /proc и syscall, без внешних утилит.

// Задаётся при сборке: -ldflags "-X main.serverVersion=1.2.0".
var serverVersion = "dev"

func readProcFirstLine(path string) string {
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	s := string(b)
	if i := strings.IndexByte(s, '\n'); i >= 0 {
		s = s[:i]
	}
	return strings.TrimSpace(s)
}

func osPrettyName() string {
	b, err := os.ReadFile("/etc/os-release")
	if err != nil {
		return runtime.GOOS
	}
	for _, line := range strings.Split(string(b), "\n") {
		if strings.HasPrefix(line, "PRETTY_NAME=") {
			return strings.Trim(strings.TrimPrefix(line, "PRETTY_NAME="), "\"")
		}
	}
	return runtime.GOOS
}

func memInfo() (totalKB, availKB int64) {
	b, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 0, 0
	}
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Fields(line)
		if len(f) < 2 {
			continue
		}
		v, _ := strconv.ParseInt(f[1], 10, 64)
		switch f[0] {
		case "MemTotal:":
			totalKB = v
		case "MemAvailable:":
			availKB = v
		}
	}
	return
}

func cpuModel() string {
	b, err := os.ReadFile("/proc/cpuinfo")
	if err != nil {
		return ""
	}
	for _, line := range strings.Split(string(b), "\n") {
		if strings.HasPrefix(line, "model name") {
			if i := strings.IndexByte(line, ':'); i >= 0 {
				return strings.TrimSpace(line[i+1:])
			}
		}
	}
	return ""
}

// cpuUsagePercent — загрузка CPU за 300 мс по /proc/stat.
func cpuUsagePercent() float64 {
	read := func() (idle, total uint64) {
		f := strings.Fields(readProcFirstLine("/proc/stat"))
		if len(f) < 5 || f[0] != "cpu" {
			return 0, 0
		}
		for i, v := range f[1:] {
			n, _ := strconv.ParseUint(v, 10, 64)
			total += n
			if i == 3 || i == 4 { // idle + iowait
				idle += n
			}
		}
		return
	}
	i1, t1 := read()
	time.Sleep(300 * time.Millisecond)
	i2, t2 := read()
	if t2 <= t1 {
		return 0
	}
	return 100 * (1 - float64(i2-i1)/float64(t2-t1))
}

func handleAdminServerInfo(w http.ResponseWriter, r *http.Request) {
	setAdminCORSHeaders(w, "GET")
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusOK)
		return
	}
	if !adminAuthorized(r) {
		writeAdminError(w, http.StatusUnauthorized, "unauthorized")
		return
	}

	hostname, _ := os.Hostname()
	memTotal, memAvail := memInfo()

	var diskTotal, diskFree uint64
	var st syscall.Statfs_t
	if err := syscall.Statfs("/", &st); err == nil {
		diskTotal = st.Blocks * uint64(st.Bsize)
		diskFree = st.Bavail * uint64(st.Bsize)
	}

	var sysUptime int64
	if f := strings.Fields(readProcFirstLine("/proc/uptime")); len(f) > 0 {
		v, _ := strconv.ParseFloat(f[0], 64)
		sysUptime = int64(v)
	}
	load := strings.Fields(readProcFirstLine("/proc/loadavg"))
	for len(load) < 3 {
		load = append(load, "0")
	}

	dbMutex.Lock()
	numPasswords := len(db.Passwords)
	numDevices := len(db.Devices)
	activeKeys := 0
	now := time.Now().Unix()
	for _, e := range db.Passwords {
		if e != nil && !e.IsDeactivated && (e.ExpiresAt == 0 || e.ExpiresAt > now) {
			activeKeys++
		}
	}
	dbMutex.Unlock()

	activeDevicesMu.Lock()
	online := len(activeDevices)
	activeDevicesMu.Unlock()

	var svcUptime int64
	if !serverStartTime.IsZero() {
		svcUptime = int64(time.Since(serverStartTime).Seconds())
	}

	info := map[string]interface{}{
		"version":         serverVersion,
		"hostname":        hostname,
		"os":              osPrettyName(),
		"kernel":          readProcFirstLine("/proc/sys/kernel/osrelease"),
		"arch":            runtime.GOARCH,
		"cpu_model":       cpuModel(),
		"cpu_cores":       runtime.NumCPU(),
		"cpu_percent":     cpuUsagePercent(),
		"load1":           load[0],
		"load5":           load[1],
		"load15":          load[2],
		"mem_total":       memTotal * 1024,
		"mem_available":   memAvail * 1024,
		"disk_total":      diskTotal,
		"disk_free":       diskFree,
		"system_uptime":   sysUptime,
		"service_uptime":  svcUptime,
		"nat":             natType,
		"active_conns":    atomic.LoadInt32(&activeConns),
		"total_conns":     atomic.LoadInt64(&totalConns),
		"online_devices":  online,
		"bytes_up":        atomic.LoadInt64(&totalBytesFromClient),
		"bytes_down":      atomic.LoadInt64(&totalBytesToClient),
		"keys_total":      numPasswords,
		"keys_active":     activeKeys,
		"devices_total":   numDevices,
		"dtls_port":       serverDiag.Port("dtls"),
		"raw_port":        serverDiag.Port("raw"),
		"direct_port":     serverDiag.Port("direct"),
		"diag_key":        serverDiag.Token(),
		"server_time":     now,
	}
	for k, v := range serverTrafficView() {
		info[k] = v
	}
	writeAdminJSON(w, http.StatusOK, info)
}
