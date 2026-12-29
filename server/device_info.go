package main

import (
	"encoding/json"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// What the owner sees about each device of a key: the phone model the app reports
// in /api/profile/status, the app version and when the device was last connected.
// Kept next to passwords.json in its own file, so the database format stays as is.

type deviceInfo struct {
	Name string `json:"name,omitempty"`
	// Custom — the name the owner gave the device; shown instead of the model.
	Custom string `json:"custom,omitempty"`
	App    string `json:"app,omitempty"`
	// AppSince — когда устройство перешло на версию App (для отметки «не обновляется»).
	AppSince int64 `json:"app_since,omitempty"`
	LastSeen int64 `json:"last_seen,omitempty"`
}

var deviceInfos = struct {
	sync.Mutex
	items map[string]*deviceInfo
	dirty bool
	saver bool
}{items: map[string]*deviceInfo{}}

func deviceInfoFile() string { return filepath.Join(filepath.Dir(dbFile), "devices_info.json") }

func loadDeviceInfos() {
	data, err := os.ReadFile(deviceInfoFile())
	if err != nil {
		return
	}
	m := map[string]*deviceInfo{}
	if json.Unmarshal(data, &m) == nil {
		deviceInfos.Lock()
		deviceInfos.items = m
		deviceInfos.Unlock()
	}
}

func cleanDeviceText(s string, max int) string {
	s = strings.TrimSpace(strings.Map(func(r rune) rune {
		if r < 32 || r == 127 {
			return -1
		}
		return r
	}, s))
	if len([]rune(s)) > max {
		s = string([]rune(s)[:max])
	}
	return s
}

func deviceInfoLocked(id string) *deviceInfo {
	d := deviceInfos.items[id]
	if d == nil {
		d = &deviceInfo{}
		deviceInfos.items[id] = d
	}
	return d
}

// noteDeviceInfo stores the model and app version a device reported.
func noteDeviceInfo(id, name, app string) {
	if id == "" {
		return
	}
	name, app = cleanDeviceText(name, 60), cleanDeviceText(app, 20)
	deviceInfos.Lock()
	d := deviceInfoLocked(id)
	if name != "" && d.Name != name {
		d.Name, deviceInfos.dirty = name, true
	}
	if app != "" && d.App != app {
		d.App, d.AppSince, deviceInfos.dirty = app, time.Now().Unix(), true
	}
	d.LastSeen = time.Now().Unix()
	deviceInfos.dirty = true
	deviceInfos.Unlock()
	scheduleDeviceInfoSave()
}

// deviceSeen marks a device as connected right now (tunnel start and end).
func deviceSeen(id string) {
	if id == "" || id == "multi" {
		return
	}
	deviceInfos.Lock()
	deviceInfoLocked(id).LastSeen = time.Now().Unix()
	deviceInfos.dirty = true
	deviceInfos.Unlock()
	scheduleDeviceInfoSave()
}

func getDeviceInfo(id string) deviceInfo {
	deviceInfos.Lock()
	defer deviceInfos.Unlock()
	if d := deviceInfos.items[id]; d != nil {
		return *d
	}
	return deviceInfo{}
}

// Writes are batched: at most one write per 30 seconds.
func scheduleDeviceInfoSave() {
	deviceInfos.Lock()
	if deviceInfos.saver {
		deviceInfos.Unlock()
		return
	}
	deviceInfos.saver = true
	deviceInfos.Unlock()
	go func() {
		time.Sleep(30 * time.Second)
		deviceInfos.Lock()
		deviceInfos.saver = false
		if !deviceInfos.dirty {
			deviceInfos.Unlock()
			return
		}
		deviceInfos.dirty = false
		data, err := json.Marshal(deviceInfos.items)
		deviceInfos.Unlock()
		if err == nil && dbFile != "" {
			tmp := deviceInfoFile() + ".tmp"
			if os.WriteFile(tmp, data, 0600) == nil {
				_ = os.Rename(tmp, deviceInfoFile())
			}
		}
	}()
}

type adminDeviceView struct {
	ID       string `json:"id"`
	Name     string `json:"name,omitempty"`
	Model    string `json:"model,omitempty"`
	Custom   string `json:"custom,omitempty"`
	App      string `json:"app,omitempty"`
	Online   bool   `json:"online"`
	LastSeen int64  `json:"last_seen,omitempty"`
	DownByte int64  `json:"down_bytes"`
	UpBytes  int64  `json:"up_bytes"`
}

// deviceViews lists the devices of a key. Called with dbMutex held.
func deviceViews(ids []string) []adminDeviceView {
	out := make([]adminDeviceView, 0, len(ids))
	for _, id := range ids {
		if id == "" || id == "multi" {
			continue
		}
		v := adminDeviceView{ID: id}
		if dev := db.Devices[id]; dev != nil {
			v.DownByte, v.UpBytes = dev.DownBytes, dev.UpBytes
		}
		activeDevicesMu.Lock()
		v.Online = activeDevices[id] > 0
		activeDevicesMu.Unlock()
		info := getDeviceInfo(id)
		v.Name, v.App, v.LastSeen = info.Name, info.App, info.LastSeen
		v.Model, v.Custom = info.Name, info.Custom
		if info.Custom != "" {
			v.Name = info.Custom
		}
		if v.Online {
			v.LastSeen = time.Now().Unix()
		}
		out = append(out, v)
	}
	return out
}

// deviceHint takes the device model a client appends to GETCONF / GETCONF_RAW
// as an extra field "dn=<url-escaped name>" (OBS 1.6.9+). Other clients send
// only the first fields; servers before this version ignore the extra one.
func deviceHint(parts []string) string {
	for _, p := range parts {
		if strings.HasPrefix(p, "dn=") {
			if v, err := url.QueryUnescape(strings.TrimPrefix(p, "dn=")); err == nil {
				return v
			}
		}
	}
	return ""
}

// POST /admin/passwords/device-name: password, device_id, name (empty — back to the model).
func handleAdminDeviceName(w http.ResponseWriter, r *http.Request) {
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
	pass, deviceID := r.FormValue("password"), r.FormValue("device_id")
	if pass == "" || deviceID == "" {
		writeAdminError(w, http.StatusBadRequest, "password and device_id are required")
		return
	}
	name := cleanDeviceText(r.FormValue("name"), 40)
	dbMutex.Lock()
	entry, exists := db.Passwords[pass]
	if !exists || entry == nil {
		dbMutex.Unlock()
		writeAdminError(w, http.StatusNotFound, "password not found")
		return
	}
	deviceInfos.Lock()
	deviceInfoLocked(deviceID).Custom = name
	deviceInfos.dirty = true
	deviceInfos.Unlock()
	view := toAdminPasswordView(pass, entry)
	dbMutex.Unlock()
	scheduleDeviceInfoSave()
	writeAdminJSON(w, http.StatusOK, view)
}
