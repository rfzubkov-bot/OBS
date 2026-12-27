package main

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// rawServer отвечает на GETCONF_RAW и keepalive; answer=false — прямой путь закрыт.
func rawServer(t *testing.T, key []byte, answer bool) *net.UDPAddr {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { pc.Close() })
	cfg, _ := NewObfsConfig("audio")
	st, _ := NewObfsState()
	go func() {
		buf, plain := make([]byte, 2000), make([]byte, 2000)
		for {
			n, from, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			m, err := obfsUnwrapPacket(key, buf[:n], plain)
			if err != nil || !answer || !strings.HasPrefix(string(plain[:m]), "GETCONF_RAW:dev|secret") {
				continue
			}
			if w, err := obfsWrapPacket(key, []byte("RAWCONF:10.0.0.2|1.1.1.1|1280"), cfg, st); err == nil {
				_, _ = pc.WriteTo(w, from)
			}
		}
	}()
	return pc.LocalAddr().(*net.UDPAddr)
}

func startDirectFirst(t *testing.T, answer bool) (chan string, *Stats, *Dispatcher) {
	t.Helper()
	key, err := deriveWrapKey("secret")
	if err != nil {
		t.Fatal(err)
	}
	defer serverAnswersKeepalive.Store(serverAnswersKeepalive.Swap(false))
	rawTunAttached.Store(false)
	rawConfUnanswered.Store(false)
	t.Setenv("OBS_DIRECT_ROUTE", "1")
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	stats := NewStats()
	d := NewDispatcherPendingTUN(ctx, stats)
	conf := make(chan string, 1)
	tp := &TurnParams{WrapKey: key, ObfsMode: "unified", RawMode: true, Transport: turnTransportUDP}
	startDirectRoute(ctx, tp, rawServer(t, key, answer), d, "dev", "secret", stats, conf)
	return conf, stats, d
}

// Прямой путь открыт: настройки приходят без единого потока VK.
func TestDirectGivesConfigWithoutVK(t *testing.T) {
	conf, stats, _ := startDirectFirst(t, true)
	select {
	case c := <-conf:
		if c != "RAWCONF:10.0.0.2|1.1.1.1|1280" {
			t.Fatal(c)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("настройки по прямому пути не пришли")
	}
	time.Sleep(200 * time.Millisecond)
	if n := stats.ActiveConnections.Load(); n != 1 {
		t.Fatal("активных до запуска туннеля:", n)
	}
}

// Белые списки: прямой путь молчит — не «подключено», не «на сервере нет RAW»,
// а поток VK принимает трафик сразу, как поднялся.
func TestDirectClosedDoesNotDisturbVK(t *testing.T) {
	conf, stats, d := startDirectFirst(t, false)
	time.Sleep(rawConfTry + time.Second)
	if stats.ActiveConnections.Load() != 0 || rawConfUnanswered.Load() || len(conf) != 0 {
		t.Fatal("молчащий прямой путь принят за рабочий или за сервер без RAW")
	}
	vk := &WorkerSlot{PrioCh: make(chan []byte, 1), SendCh: make(chan []byte, 1)}
	d.mu.Lock()
	d.vkSlots = append(d.vkSlots, vk)
	d.rebuildLocked()
	ok := len(d.workers) == 1 && d.workers[0] == vk && !vk.Standby.Load()
	d.mu.Unlock()
	if !ok {
		t.Fatal("трафик не идёт через VK")
	}
}

// VPN поднялся по прямому пути до VK, затем включились белые списки: появившийся
// поток VK забирает трафик на первом же шаге, без штрафов и ожидания.
func TestWhitelistRightAfterDirectStart(t *testing.T) {
	defer whitelistMode.Store(whitelistMode.Swap(false))
	slot := func() *WorkerSlot { return &WorkerSlot{PrioCh: make(chan []byte, 1), SendCh: make(chan []byte, 1)} }
	direct, vk := slot(), slot()
	d := &Dispatcher{directSlots: []*WorkerSlot{direct}, useDirect: true}
	d.rebuildLocked()
	r := newDirectRoute(d)
	whitelistMode.Store(true)
	d.vkSlots = []*WorkerSlot{vk}
	r.step(time.Now())
	if len(d.workers) != 1 || d.workers[0] != vk || vk.Standby.Load() || !r.holdUntil.IsZero() {
		t.Fatal("поток VK не принял трафик сразу")
	}
}

func TestDataCopiesGrowOnLoss(t *testing.T) {
	var j lossJournal
	j.note(true, lossCount{up: 30, upLost: 10})
	if j.dataDupLimit(true) != dataDupPerSec {
		t.Fatal("решение по слишком малому числу замеров")
	}
	j.note(true, lossCount{up: 30})
	if j.dataDupLimit(true) != dataDupLossPerSec || j.dataDupLimit(false) != dataDupPerSec {
		t.Fatal("предел при потерях не поднят или поднят не на том пути")
	}
	for i := 0; i < 40; i++ {
		j.note(true, lossCount{up: 20})
	}
	if j.dataDupLimit(true) != dataDupPerSec {
		t.Fatal("потери кончились, а предел прежний")
	}
}
