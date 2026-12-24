package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestPruneReports(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	put := func(name string, age time.Duration) {
		p := filepath.Join(dir, name)
		if err := os.WriteFile(p, make([]byte, 10), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.Chtimes(p, now.Add(-age), now.Add(-age)); err != nil {
			t.Fatal(err)
		}
	}
	put("new", time.Hour)
	put("mid", 2*time.Hour)
	put("over", 3*time.Hour)
	put("old", 15*24*time.Hour)
	pruneReports(dir, now, 25)
	got := reportFiles(dir)
	if len(got) != 2 || filepath.Base(got[0].path) != "new" || filepath.Base(got[1].path) != "mid" {
		t.Fatalf("left %v", got)
	}
}

// Отчёт предельного размера доходит до файла; остальные запросы ограничены 64 КБ.
func TestReportEndToEnd(t *testing.T) {
	oldDB, oldFile := db, dbFile
	defer func() { db, dbFile = oldDB, oldFile }()
	const pass = "test-pass"
	dbFile = filepath.Join(t.TempDir(), "passwords.json")
	db = &Database{Passwords: map[string]*PasswordEntry{pass: {Label: "Тест"}}}

	mux := http.NewServeMux()
	mux.HandleFunc("/api/profile/challenge", handleAPIProfileChallenge)
	mux.HandleFunc("/api/report", handleAPIReport)
	mux.HandleFunc("/small", func(w http.ResponseWriter, r *http.Request) {
		if r.ParseForm() != nil {
			w.WriteHeader(http.StatusBadRequest)
		}
	})
	srv := httptest.NewServer(limitAPIBody(mux))
	defer srv.Close()

	send := func(key, report string) int {
		resp, err := http.Post(srv.URL+"/api/profile/challenge", "", nil)
		if err != nil {
			t.Fatal(err)
		}
		var c struct{ Nonce string }
		json.NewDecoder(resp.Body).Decode(&c)
		resp.Body.Close()
		mac := hmac.New(sha256.New, []byte(key))
		mac.Write([]byte("report\ndev-1\n" + c.Nonce))
		resp, err = http.PostForm(srv.URL+"/api/report", url.Values{
			"device_id": {"dev-1"}, "nonce": {c.Nonce}, "key_id": {profileKeyID(key)},
			"proof": {hex.EncodeToString(mac.Sum(nil))}, "report": {report},
		})
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		return resp.StatusCode
	}
	report := strings.Repeat("я", 100_000) // предел приложения, DailyReport.LIMIT
	if code := send("wrong", "x"); code != http.StatusUnauthorized {
		t.Fatalf("чужой ключ: %d", code)
	}
	if code := send(pass, report); code != http.StatusOK {
		t.Fatalf("большой отчёт: %d", code)
	}
	files := reportFiles(reportsDir())
	if len(files) != 1 {
		t.Fatalf("файлов: %d", len(files))
	}
	data, _ := os.ReadFile(files[0].path)
	if !strings.Contains(string(data), "«Тест»") || !strings.Contains(string(data), report) {
		t.Fatal("отчёт сохранён не полностью")
	}
	resp, err := http.PostForm(srv.URL+"/small", url.Values{"x": {report}})
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("обычный запрос без предела: %d", resp.StatusCode)
	}
}
