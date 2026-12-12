package main

import (
	"bufio"
	"context"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestReleaseTargetOnlyGitHubReleasesOn443(t *testing.T) {
	for _, ok := range []string{"api.github.com:443", "github.com:443", "objects.githubusercontent.com:443", "release-assets.githubusercontent.com:443", "API.GitHub.com.:443"} {
		if _, allowed := releaseTarget(ok); !allowed {
			t.Errorf("%s refused", ok)
		}
	}
	for _, no := range []string{"api.github.com:80", "example.com:443", "api.github.com.example.com:443", "github.com", "127.0.0.1:443", "evilgithub.com:443"} {
		if _, allowed := releaseTarget(no); allowed {
			t.Errorf("%s allowed", no)
		}
	}
}

// The proxy answers CONNECT to a release host with 200 and joins the client to what
// dial (the tunnel) returns; other hosts get 403, other methods 405.
func TestReleaseProxyConnectsReleaseHostsOnly(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	// «The internet inside the tunnel»: an echo server.
	echo, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echo.Close()
	go func() {
		for {
			c, err := echo.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	var dialed []netip.AddrPort
	dial := func(ctx context.Context, to netip.AddrPort) (net.Conn, error) {
		dialed = append(dialed, to)
		return net.Dial("tcp", echo.Addr().String())
	}
	old := releaseLookup
	releaseLookup = func(context.Context, string, func(context.Context, netip.AddrPort) (net.Conn, error)) (netip.Addr, error) {
		return netip.MustParseAddr("140.82.121.6"), nil
	}
	defer func() { releaseLookup = old }()

	go serveReleaseProxy(ctx, "127.0.0.1:19124", dial)
	time.Sleep(150 * time.Millisecond)

	connect := func(target string) (net.Conn, *bufio.Reader, *http.Response) {
		c, err := net.Dial("tcp", "127.0.0.1:19124")
		if err != nil {
			t.Fatal(err)
		}
		io.WriteString(c, "CONNECT "+target+" HTTP/1.1\r\nHost: "+target+"\r\n\r\n")
		br := bufio.NewReader(c)
		resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodConnect})
		if err != nil {
			t.Fatal(err)
		}
		return c, br, resp
	}

	c, br, resp := connect("api.github.com:443")
	if resp.StatusCode != 200 {
		t.Fatalf("release host: %d", resp.StatusCode)
	}
	io.WriteString(c, "ping")
	got := make([]byte, 4)
	if _, err := io.ReadFull(br, got); err != nil || string(got) != "ping" {
		t.Fatalf("bytes did not pass: %q %v", got, err)
	}
	c.Close()
	if len(dialed) != 1 || dialed[0] != netip.MustParseAddrPort("140.82.121.6:443") {
		t.Fatalf("dialed %v", dialed)
	}

	c, _, resp = connect("example.com:443")
	c.Close()
	if resp.StatusCode != 403 {
		t.Fatalf("other host: %d", resp.StatusCode)
	}

	g, err := net.Dial("tcp", "127.0.0.1:19124")
	if err != nil {
		t.Fatal(err)
	}
	io.WriteString(g, "GET http://api.github.com/ HTTP/1.1\r\nHost: api.github.com\r\n\r\n")
	resp, err = http.ReadResponse(bufio.NewReader(g), nil)
	g.Close()
	if err != nil || resp.StatusCode != 405 {
		t.Fatalf("plain GET: %v %v", resp, err)
	}
	if len(dialed) != 1 {
		t.Fatalf("refused requests reached the tunnel: %v", dialed)
	}
}

// When the system DNS does not know the name, it is asked over TCP inside the tunnel.
func TestLookupFallsBackToDNSInsideTheTunnel(t *testing.T) {
	dnsSrv, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer dnsSrv.Close()
	go func() {
		for {
			c, err := dnsSrv.Accept()
			if err != nil {
				return
			}
			go answerDNSOverTCP(c, [4]byte{140, 82, 121, 6})
		}
	}()
	var asked []netip.AddrPort
	dial := func(ctx context.Context, to netip.AddrPort) (net.Conn, error) {
		asked = append(asked, to)
		return net.Dial("tcp", dnsSrv.Addr().String())
	}
	ip, err := lookupViaTunnel(context.Background(), "qwdtt-release-test.invalid", dial)
	if err != nil {
		t.Fatal(err)
	}
	if ip != netip.MustParseAddr("140.82.121.6") {
		t.Fatalf("got %v", ip)
	}
	if len(asked) == 0 || asked[0] != tunnelDNS[0] {
		t.Fatalf("tunnel DNS not asked: %v", asked)
	}
}

// answerDNSOverTCP answers every A question on c with ip (DNS over TCP framing).
func answerDNSOverTCP(c net.Conn, ip [4]byte) {
	defer c.Close()
	for {
		var l [2]byte
		if _, err := io.ReadFull(c, l[:]); err != nil {
			return
		}
		msg := make([]byte, int(l[0])<<8|int(l[1]))
		if _, err := io.ReadFull(c, msg); err != nil {
			return
		}
		var p dnsmessage.Parser
		h, err := p.Start(msg)
		if err != nil {
			return
		}
		q, err := p.Question()
		if err != nil {
			return
		}
		b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: h.ID, Response: true, RecursionAvailable: true})
		b.EnableCompression()
		b.StartQuestions()
		b.Question(q)
		b.StartAnswers()
		if q.Type == dnsmessage.TypeA && strings.HasSuffix(q.Name.String(), ".invalid.") {
			b.AResource(dnsmessage.ResourceHeader{Name: q.Name, Class: dnsmessage.ClassINET, TTL: 60}, dnsmessage.AResource{A: ip})
		}
		out, err := b.Finish()
		if err != nil {
			return
		}
		c.Write([]byte{byte(len(out) >> 8), byte(len(out))})
		c.Write(out)
	}
}
