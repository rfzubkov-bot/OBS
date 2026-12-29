package main

import "testing"

func TestLoopbackAddressesStayUnbound(t *testing.T) {
	for _, a := range []string{"127.0.0.1:9000", "[::1]:53", "localhost:1080", "127.0.0.1"} {
		if !isLoopbackAddress(a) {
			t.Errorf("%s должен считаться локальным", a)
		}
	}
	for _, a := range []string{"0.0.0.0:0", ":0", "[::]:0", "87.240.1.1:3478", "vk.com:443"} {
		if isLoopbackAddress(a) {
			t.Errorf("%s не локальный", a)
		}
	}
}

func TestNetControlWithoutHandleDoesNothing(t *testing.T) {
	boundNetHandle.Store(0)
	if err := netControl("udp", "1.2.3.4:5", nil); err != nil {
		t.Fatal(err)
	}
}
