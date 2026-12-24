package main

import (
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// Дополнения admin API для приложения OBS: смена пароля ключа, WARP,
// резервная копия и восстановление ключей.

var customPasswordRe = regexp.MustCompile(`^[A-Za-z0-9._-]{6,64}$`)

func validateCustomPassword(p string) error {
	if !customPasswordRe.MatchString(p) {
		return fmt.Errorf("password must be 6-64 characters: latin letters, digits, . _ -")
	}
	if db.MainPassword != "" && p == db.MainPassword {
		return fmt.Errorf("password is already used")
	}
	if _, exists := db.Passwords[p]; exists {
		return fmt.Errorf("password is already used")
	}
	return nil
}

func adminPreamble(w http.ResponseWriter, r *http.Request, methods string) bool {
	setAdminCORSHeaders(w, methods)
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusOK)
		return false
	}
	if !adminAuthorized(r) {
		writeAdminError(w, http.StatusUnauthorized, "unauthorized")
		return false
	}
	return true
}

// POST /admin/passwords/rename — Form: password, new_password.
// Привязки устройств переносятся на новый пароль; подключения со старым паролем
// разрываются, приложение клиента должно получить новый ключ.
func handleAdminRenamePassword(w http.ResponseWriter, r *http.Request) {
	if !adminPreamble(w, r, "POST") {
		return
	}
	oldPass := r.FormValue("password")
	newPass := strings.TrimSpace(r.FormValue("new_password"))

	dbMutex.Lock()
	entry, ok := db.Passwords[oldPass]
	if !ok || entry == nil {
		dbMutex.Unlock()
		writeAdminError(w, http.StatusNotFound, "password not found")
		return
	}
	if err := validateCustomPassword(newPass); err != nil {
		dbMutex.Unlock()
		writeAdminError(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := serverWrapKeys.AddPassword(newPass); err != nil {
		dbMutex.Unlock()
		writeAdminError(w, http.StatusInternalServerError, "failed to create WRAP key")
		return
	}
	oldID, newID := wrapKeyID(oldPass), wrapKeyID(newPass)
	for _, dev := range db.Devices {
		if dev == nil {
			continue
		}
		if dev.OwnerID == oldID {
			dev.OwnerID = newID
		}
		if dev.RawOwnerID == oldID {
			dev.RawOwnerID = newID
		}
	}
	delete(db.Passwords, oldPass)
	db.Passwords[newPass] = entry
	disconnectCredentialConnections(oldPass)
	serverWrapKeys.RemovePassword(oldPass)
	saveDB()
	view := toAdminPasswordView(newPass, entry)
	dbMutex.Unlock()
	writeAdminJSON(w, http.StatusOK, view)
}

// GET /admin/warp — состояние; POST /admin/warp (enabled=1|0) — включить/выключить.
func handleAdminWarp(w http.ResponseWriter, r *http.Request) {
	if !adminPreamble(w, r, "GET, POST") {
		return
	}
	if r.Method == http.MethodPost {
		enabled := r.FormValue("enabled") == "1" || r.FormValue("enabled") == "true"
		if err := setWarpEnabled(enabled); err != nil {
			st := warpStatus()
			st["error"] = err.Error()
			writeAdminJSON(w, http.StatusBadGateway, st)
			return
		}
	}
	st := warpStatus()
	st["routed"] = warpAppliedList()
	writeAdminJSON(w, http.StatusOK, st)
}

// GET /admin/warp/test — проверка WARP с сервера и список адресов клиентов.
func handleAdminWarpTest(w http.ResponseWriter, r *http.Request) {
	if !adminPreamble(w, r, "GET") {
		return
	}
	syncWarpRules()
	res := warpSelfTest()
	st := warpStatus()
	res["status"] = st
	res["routed"] = warpAppliedList()
	res["wanted"] = warpWantedList()
	writeAdminJSON(w, http.StatusOK, res)
}

type backupFile struct {
	Format    string          `json:"format"`
	CreatedAt int64           `json:"created_at"`
	Database  json.RawMessage `json:"database"`
	WgKeys    string          `json:"wg_keys,omitempty"`
	Warp      json.RawMessage `json:"warp,omitempty"`
}

const backupFormat = "obs-wdtt-backup-1"

// GET /admin/backup — ключи, устройства и ключи WireGuard сервера одним JSON.
func handleAdminBackup(w http.ResponseWriter, r *http.Request) {
	if !adminPreamble(w, r, "GET") {
		return
	}
	dir := filepath.Dir(dbFile)
	dbMutex.Lock()
	data, err := json.Marshal(db)
	dbMutex.Unlock()
	if err != nil {
		writeAdminError(w, http.StatusInternalServerError, "backup failed")
		return
	}
	b := backupFile{Format: backupFormat, CreatedAt: time.Now().Unix(), Database: data}
	if keys, err := os.ReadFile(filepath.Join(dir, "wg-keys.dat")); err == nil {
		b.WgKeys = string(keys)
	}
	if wc, err := os.ReadFile(filepath.Join(dir, "warp.json")); err == nil && json.Valid(wc) {
		b.Warp = wc
	}
	writeAdminJSON(w, http.StatusOK, b)
}

// POST /admin/restore — тело: JSON резервной копии. Файлы записываются в
// каталог конфигурации, затем сервис перезапускается (systemd Restart=always).
func handleAdminRestore(w http.ResponseWriter, r *http.Request) {
	if !adminPreamble(w, r, "POST") {
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, 16<<20))
	if err != nil {
		writeAdminError(w, http.StatusBadRequest, "read failed")
		return
	}
	var b backupFile
	if err := json.Unmarshal(body, &b); err != nil || b.Format != backupFormat {
		writeAdminError(w, http.StatusBadRequest, "not an OBS backup")
		return
	}
	var check struct {
		Passwords map[string]*PasswordEntry `json:"passwords"`
		Devices   map[string]*ClientDevice  `json:"devices"`
	}
	if err := json.Unmarshal(b.Database, &check); err != nil || check.Passwords == nil {
		writeAdminError(w, http.StatusBadRequest, "backup has no keys")
		return
	}
	dir := filepath.Dir(dbFile)
	write := func(name string, data []byte) error {
		tmp := filepath.Join(dir, "."+name+".restore")
		if err := os.WriteFile(tmp, data, 0600); err != nil {
			return err
		}
		return os.Rename(tmp, filepath.Join(dir, name))
	}
	dbMutex.Lock()
	err = write(filepath.Base(dbFile), b.Database)
	if err == nil && strings.Count(strings.TrimSpace(b.WgKeys), "\n") >= 3 {
		err = write("wg-keys.dat", []byte(b.WgKeys))
	}
	if err == nil && len(b.Warp) > 0 {
		err = write("warp.json", b.Warp)
	}
	if err == nil {
		// Не даём фоновому сохранению перезаписать восстановленную базу.
		restoringDB = true
	}
	dbMutex.Unlock()
	if err != nil {
		writeAdminError(w, http.StatusInternalServerError, "restore failed: "+err.Error())
		return
	}
	log.Printf("[RESTORE] Восстановлено ключей: %d, устройств: %d. Перезапуск.", len(check.Passwords), len(check.Devices))
	writeAdminJSON(w, http.StatusOK, map[string]interface{}{"success": true, "keys": len(check.Passwords), "devices": len(check.Devices)})
	go func() {
		time.Sleep(800 * time.Millisecond)
		os.Exit(0)
	}()
}

// restoringDB — после восстановления база на диске новее, чем в памяти.
var restoringDB bool

func registerAdminExtRoutes(mux *http.ServeMux) {
	mux.HandleFunc("/admin/passwords/rename", handleAdminRenamePassword)
	mux.HandleFunc("/admin/warp", handleAdminWarp)
	mux.HandleFunc("/admin/warp/test", handleAdminWarpTest)
	mux.HandleFunc("/admin/backup", handleAdminBackup)
	mux.HandleFunc("/admin/reports", handleAdminReports)
	mux.HandleFunc("/admin/restart", handleAdminRestart)
	mux.HandleFunc("/admin/passwords/device-name", handleAdminDeviceName)
	mux.HandleFunc("/admin/restore", handleAdminRestore)
}
