package main

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func tdReset(t *testing.T) {
	teamsDiskPath = filepath.Join(t.TempDir(), "teams-creds.json")
	teamsCredCache = map[int]teamsCachedCred{}
	teamsCredPending = map[int]bool{}
	teamsDiskLoaded = true
}

func tdRestart() {
	teamsCredCache = map[int]teamsCachedCred{}
	teamsCredPending = map[int]bool{}
	teamsDiskLoaded = false
	teamsAnyPending.Store(false)
}

func tdPut(key string, minted time.Time) {
	teamsCredMu.Lock()
	teamsCredCache[hashCacheKey(key)] = teamsCachedCred{creds: TurnCredentials{Username: "u", Password: "p", ExpiresAt: minted.Add(8 * time.Hour)}, mintedAt: minted}
	teamsDiskSaveLocked()
	teamsCredMu.Unlock()
}

func tdLoad(now time.Time) int {
	teamsCredMu.Lock()
	defer teamsCredMu.Unlock()
	teamsDiskLoadLocked(now)
	return len(teamsCredCache)
}

func TestReadyCredsSurviveRestart(t *testing.T) {
	tdReset(t)
	now := time.Now()
	tdPut("a#0", now)
	teamsMarkInUse("a#0")
	teamsMarkReady()
	tdRestart()
	if n := tdLoad(now.Add(time.Minute)); n != 1 {
		t.Fatalf("want 1 reused, got %d", n)
	}
	if fi, err := os.Stat(teamsDiskPath); err != nil || fi.Size() == 0 {
		t.Fatal("file missing")
	}
}

func TestPendingCredsDroppedAfterRestart(t *testing.T) {
	tdReset(t)
	now := time.Now()
	tdPut("a#0", now)
	teamsMarkInUse("a#0") // no READY
	tdRestart()
	if n := tdLoad(now.Add(time.Minute)); n != 0 {
		t.Fatalf("pending entry must be dropped, got %d", n)
	}
	tdRestart()
	if n := tdLoad(now.Add(2 * time.Minute)); n != 0 {
		t.Fatalf("dropped entry must be gone from disk, got %d", n)
	}
}

func TestOldCredsNotReused(t *testing.T) {
	tdReset(t)
	now := time.Now()
	// Срок VK ~8 ч: за 3 ч до конца креды ещё в деле (2.1.9: почти весь срок).
	tdPut("a#0", now.Add(-5*time.Hour))
	tdRestart()
	if n := tdLoad(now); n != 1 {
		t.Fatalf("5 h old entry with 3 h left must load, got %d", n)
	}
	// Позже конца срока — уже нет.
	tdReset(t)
	tdPut("a#0", now.Add(-8*time.Hour-time.Minute))
	tdRestart()
	if n := tdLoad(now); n != 0 {
		t.Fatalf("expired entry must not load, got %d", n)
	}
}

func TestForgetRemovesFromDisk(t *testing.T) {
	tdReset(t)
	now := time.Now()
	tdPut("a#0", now)
	teamsCredMu.Lock()
	teamsForgetLocked(hashCacheKey("a#0"))
	teamsCredMu.Unlock()
	tdRestart()
	if n := tdLoad(now); n != 0 {
		t.Fatalf("forgotten entry reloaded: %d", n)
	}
}
