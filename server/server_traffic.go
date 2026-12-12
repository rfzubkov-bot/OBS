package main

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"syscall"
	"time"
)

// Server traffic for the owner: this month and all time. The live counters
// (totalBytesFromClient / totalBytesToClient) restart from zero with the service,
// so every stats tick adds what passed since the previous tick to totals kept in
// server_traffic.json next to passwords.json.

type monthTraffic struct {
	Up   int64 `json:"up"`
	Down int64 `json:"down"`
}

type serverTrafficFile struct {
	TotalUp   int64                    `json:"total_up"`
	TotalDown int64                    `json:"total_down"`
	Since     int64                    `json:"since"`
	Months    map[string]*monthTraffic `json:"months"`
}

var serverTraffic = struct {
	sync.Mutex
	data             serverTrafficFile
	lastUp, lastDown int64
}{data: serverTrafficFile{Months: map[string]*monthTraffic{}}}

func serverTrafficPath() string { return filepath.Join(filepath.Dir(dbFile), "server_traffic.json") }

// loadServerTraffic reads the totals. Without the file (first start after the
// update) the all-time total starts from what the keys' devices already used.
// Called with dbMutex free, after the database is loaded.
func loadServerTraffic() {
	var f serverTrafficFile
	if data, err := os.ReadFile(serverTrafficPath()); err == nil && json.Unmarshal(data, &f) == nil {
		if f.Months == nil {
			f.Months = map[string]*monthTraffic{}
		}
	} else {
		f = serverTrafficFile{Since: time.Now().Unix(), Months: map[string]*monthTraffic{}}
		dbMutex.Lock()
		for _, d := range db.Devices {
			if d != nil {
				f.TotalUp += d.UpBytes
				f.TotalDown += d.DownBytes
			}
		}
		dbMutex.Unlock()
	}
	serverTraffic.Lock()
	serverTraffic.data = f
	serverTraffic.Unlock()
}

// noteServerTraffic adds what passed since the previous call (live counters).
func noteServerTraffic(up, down int64) {
	serverTraffic.Lock()
	defer serverTraffic.Unlock()
	du, dd := up-serverTraffic.lastUp, down-serverTraffic.lastDown
	if du < 0 || dd < 0 {
		du, dd = up, down
	}
	serverTraffic.lastUp, serverTraffic.lastDown = up, down
	if du == 0 && dd == 0 {
		return
	}
	d := &serverTraffic.data
	d.TotalUp += du
	d.TotalDown += dd
	key := time.Now().Format("2006-01")
	m := d.Months[key]
	if m == nil {
		m = &monthTraffic{}
		d.Months[key] = m
	}
	m.Up += du
	m.Down += dd
}

func saveServerTraffic() {
	if dbFile == "" {
		return
	}
	serverTraffic.Lock()
	data, err := json.Marshal(serverTraffic.data)
	serverTraffic.Unlock()
	if err != nil {
		return
	}
	tmp := serverTrafficPath() + ".tmp"
	if os.WriteFile(tmp, data, 0600) == nil {
		_ = os.Rename(tmp, serverTrafficPath())
	}
}

// serverTrafficView: this month and all time, for /admin/server.
func serverTrafficView() map[string]int64 {
	serverTraffic.Lock()
	defer serverTraffic.Unlock()
	d := serverTraffic.data
	m := d.Months[time.Now().Format("2006-01")]
	if m == nil {
		m = &monthTraffic{}
	}
	return map[string]int64{
		"traffic_month_up":   m.Up,
		"traffic_month_down": m.Down,
		"traffic_total_up":   d.TotalUp,
		"traffic_total_down": d.TotalDown,
		"traffic_since":      d.Since,
	}
}

// POST /admin/restart: the service saves its data and exits; systemd
// (Restart=always) starts it again in about 5 seconds.
func handleAdminRestart(w http.ResponseWriter, r *http.Request) {
	setAdminCORSHeaders(w, "POST")
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusOK)
		return
	}
	if !adminAuthorized(r) {
		writeAdminError(w, http.StatusUnauthorized, "unauthorized")
		return
	}
	if r.Method != http.MethodPost {
		writeAdminError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	writeAdminJSON(w, http.StatusOK, map[string]interface{}{"ok": true})
	go func() {
		time.Sleep(500 * time.Millisecond)
		_ = syscall.Kill(os.Getpid(), syscall.SIGTERM)
	}()
}
