package main

import (
	"os"
	"path/filepath"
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
