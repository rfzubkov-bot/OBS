package main

import (
	"net"
	"reflect"
	"strconv"
	"testing"
)

func TestSplitArgsKeepsQuotedComment(t *testing.T) {
	got := splitArgs(`PREROUTING -i wdtt0 -p tcp -m comment --comment "WDTT_MANAGED_TCPSPLIT" -j TPROXY --on-port 41234`)
	want := []string{"PREROUTING", "-i", "wdtt0", "-p", "tcp", "-m", "comment", "--comment", "WDTT_MANAGED_TCPSPLIT", "-j", "TPROXY", "--on-port", "41234"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %q", got)
	}
}

func TestClientSubnet(t *testing.T) {
	for ip, want := range map[string]bool{
		"10.66.1.5": true, "10.70.3.9": true, "10.67.1.5": false, "8.8.8.8": false, "10.660.1.1": false,
	} {
		if got := clientSubnet(net.ParseIP(ip)); got != want {
			t.Errorf("%s: got %v", ip, got)
		}
	}
}

func TestSplitBroken(t *testing.T) {
	if !splitBroken(100, 0) || splitBroken(10, 0) || splitBroken(100, 3) || splitBroken(-1, 0) {
		t.Fatal("splitBroken")
	}
}

func TestSplitRuleBeforeWarp(t *testing.T) {
	for _, inst := range []string{"wdtt", "obs"} {
		nftPrefix = inst
		if p, _ := strconv.Atoi(splitRulePref()); p >= 2406 {
			t.Fatalf("%s: pref %d must be before WARP rules", inst, p)
		}
	}
	nftPrefix = "wdtt"
}

func TestFreshestTwo(t *testing.T) {
	mk := func(rx int64, slow bool) *downlinkWorker {
		w := &downlinkWorker{}
		w.lastRx.Store(rx)
		w.slow.Store(slow)
		return w
	}
	ws := []*downlinkWorker{mk(100, false), mk(900, true), mk(500, false), mk(300, false)}
	a, b := freshestTwo(ws)
	if a != ws[2] || b != ws[3] {
		t.Fatal("must pick two freshest healthy streams")
	}
	if a, b = freshestTwo(ws[:1]); a != ws[0] || b != nil {
		t.Fatal("single stream")
	}
}

func TestServerIsSetupPacket(t *testing.T) {
	p := make([]byte, 40)
	p[0], p[9] = 0x45, 6
	p[33] = 0x12 // SYN-ACK
	if !isSetupPacket(p) {
		t.Fatal("syn-ack")
	}
	p[33] = 0x10
	if isSetupPacket(p) {
		t.Fatal("plain ack")
	}
}
