package main

import (
	"net/netip"
	"testing"
)

func TestSizedEchoPacket(t *testing.T) {
	src, dst := netip.MustParseAddr("172.16.0.2"), netip.MustParseAddr("1.1.1.1")
	for _, size := range []int{28, 600, 1000, 1240} {
		p := sizedEchoPacket(src, dst, 7, size)
		if len(p) != size || int(p[2])<<8|int(p[3]) != size {
			t.Fatalf("размер %d: %d", size, len(p))
		}
		if inetSum(p[:20]) != 0 || inetSum(p[20:]) != 0 {
			t.Fatalf("размер %d: контрольная сумма", size)
		}
	}
}
