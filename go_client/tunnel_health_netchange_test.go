package main

import (
	"context"
	"strings"
	"testing"
	"time"
)

func TestWaitNetChangeSettled(t *testing.T) {
	defer netChangeAt.Store(0)
	netChangeAt.Store(0)
	if !waitNetChangeSettled(context.Background()) {
		t.Fatal("без NET_CHANGE ждать не нужно")
	}
	netChangeAt.Store(time.Now().Add(-netChangeSettle - time.Second).UnixNano())
	if !waitNetChangeSettled(context.Background()) {
		t.Fatal("давняя смена сети не должна задерживать")
	}
	netChangeAt.Store(time.Now().UnixNano())
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if waitNetChangeSettled(ctx) {
		t.Fatal("остановленный процесс не должен брать креды")
	}
}

func TestTeamsCredsFromEarlierRun(t *testing.T) {
	teamsCredMu.Lock()
	saved := teamsCredCache
	teamsCredCache = map[int]teamsCachedCred{}
	teamsCredMu.Unlock()
	defer func() { teamsCredMu.Lock(); teamsCredCache = saved; teamsCredMu.Unlock() }()

	link, id := "earlier-run-link", 100
	key := hashCacheKey(teamsCallKey(link, id))
	teamsCredMu.Lock()
	teamsCredCache[key] = teamsCachedCred{mintedAt: processStartedAt.Add(-time.Hour)}
	teamsCredMu.Unlock()
	if !teamsCredsFromEarlierRun(link, id) {
		t.Fatal("креды до запуска процесса — от прошлого запуска")
	}
	teamsCredMu.Lock()
	teamsCredCache[key] = teamsCachedCred{mintedAt: time.Now()}
	teamsCredMu.Unlock()
	if teamsCredsFromEarlierRun(link, id) {
		t.Fatal("свежие креды — не от прошлого запуска")
	}
}

func TestIsNetDownErr(t *testing.T) {
	for _, s := range []string{
		"transport writer: write udp 10.219.213.180:41406->95.163.34.163:19302: write: network is unreachable",
		"dial udp 1.2.3.4:19302: connect: no route to host",
	} {
		if !isNetDownErr(strings.ToLower(s)) {
			t.Fatalf("не распознано: %s", s)
		}
	}
	if isNetDownErr("write: broken pipe") {
		t.Fatal("broken pipe — не «нет сети»")
	}
}
