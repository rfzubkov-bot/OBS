package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestReportsOverview(t *testing.T) {
	oldDB, oldFile := db, dbFile
	defer func() { db, dbFile = oldDB, oldFile }()
	dbFile = filepath.Join(t.TempDir(), "passwords.json")
	db = &Database{Passwords: map[string]*PasswordEntry{
		"pass-a": {Label: "Тихий"}, "pass-b": {Label: "Шумный"}, "pass-c": {Label: "Молчит"},
	}}
	if err := os.MkdirAll(reportsDir(), 0o700); err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	put := func(day, pass, label, body string, age time.Duration) {
		p := filepath.Join(reportsDir(), day+"_"+profileKeyID(pass)[:8]+"_00000001.txt")
		os.WriteFile(p, []byte("===== ключ «"+label+"» =====\nAndroid\n"+body+"\n"), 0o600)
		os.Chtimes(p, now.Add(-age), now.Add(-age))
	}
	put("2026-12-26", "pass-a", "Тихий", "[СВОДКА] сбоев связи: 0", time.Hour)
	put("2026-12-26", "pass-b", "Шумный", "[СВОДКА] сбоев связи: 12", 3*time.Hour)
	put("2026-12-25", "pass-b", "Шумный", "[СВОДКА] сбоев связи: 99", 30*time.Hour)

	noteRejectAt("срок закончился", "Молчит", "dev-x", now)
	noteRejectAt("срок закончился", "Молчит", "dev-x", now.Add(time.Minute))
	noteRejectAt("срок закончился", "Молчит", "dev-x", now.Add(11*time.Minute))

	got := reportsOverview(now)
	if a, b := strings.Index(got, "Шумный"), strings.Index(got, "Тихий"); a < 0 || b < a {
		t.Fatalf("порядок: %s", got)
	}
	if strings.Contains(got, "99") || !strings.Contains(got, "сбоев связи: 12") {
		t.Fatalf("нужен последний отчёт: %s", got)
	}
	if !strings.Contains(got, "«Молчит» · отчётов нет") {
		t.Fatalf("нет ключа без отчётов: %s", got)
	}
	if n := strings.Count(got, "срок закончился"); n != 2 || !strings.Contains(got, "повторов до этого: 1") {
		t.Fatalf("отказы (%d): %s", n, got)
	}
	if strings.Contains(got, "pass-") || strings.Contains(got, "dev-x") {
		t.Fatalf("секреты в сводке: %s", got)
	}
}
