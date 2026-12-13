// telemostprobe — пробный замер TURN Яндекс Телемоста (план «Запасной канал через
// Яндекс Телемост», шаг 1). Вход гостем по ссылке на комнату, как в olcrtc
// (openlibrecommunity/olcrtc, WTFPL): REST connection → WebSocket hello → serverHello
// с rtcConfiguration.iceServers. Затем для каждого TURN: Allocate, CreatePermission на
// адрес нашего сервера, сколько allocation даёт одна пара логин/пароль.
//
// Запуск (с компьютера или телефона в России):
//
//	go run ./cmd/telemostprobe -room https://telemost.yandex.ru/j/XXXX -peer <IP сервера>:56000
//
// Логины и пароли TURN в вывод не попадают.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/gorilla/websocket"
	"github.com/pion/logging"
	"github.com/pion/transport/v4/stdnet"
	"github.com/pion/turn/v5"
)

const apiBase = "https://cloud-api.yandex.ru/telemost_front/v2/telemost"
const ua = "Mozilla/5.0 (X11; Linux x86_64; rv:149.0) Gecko/20100101 Firefox/149.0"

type connInfo struct {
	RoomID       string `json:"room_id"`
	PeerID       string `json:"peer_id"`
	Credentials  string `json:"credentials"`
	ClientConfig struct {
		MediaServerURL string `json:"media_server_url"`
	} `json:"client_configuration"`
}

type iceServer struct {
	URLs       []string
	Username   string
	Credential string
}

func main() {
	room := flag.String("room", "", "ссылка на комнату Телемоста")
	peer := flag.String("peer", "", "адрес нашего сервера ip:port для CreatePermission")
	allocs := flag.Int("allocs", 10, "сколько allocation пробовать на одних кредах")
	flag.Parse()
	if *room == "" || *peer == "" {
		fmt.Fprintln(os.Stderr, "нужны -room и -peer")
		os.Exit(2)
	}
	peerAddr, err := net.ResolveUDPAddr("udp4", *peer)
	if err != nil {
		fail("адрес сервера: %v", err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()

	info, err := connection(ctx, *room)
	if err != nil {
		fail("вход в комнату: %v", err)
	}
	fmt.Printf("[1] Вход гостем: ок, медиасервер %s\n", hostOf(info.ClientConfig.MediaServerURL))

	servers, raw, err := serverHello(ctx, info)
	if err != nil {
		fail("сигнализация: %v", err)
	}
	fmt.Printf("[2] serverHello: ICE-серверов %d\n", len(servers))
	if len(servers) == 0 {
		fmt.Printf("    rtcConfiguration нет; ключи serverHello: %s\n", raw)
		os.Exit(1)
	}
	for _, s := range servers {
		fmt.Printf("    %s (логин %d симв., срок: %s)\n", strings.Join(s.URLs, " "), len(s.Username), expiry(s.Username))
	}

	for _, s := range servers {
		if s.Username == "" {
			continue
		}
		for _, u := range s.URLs {
			probeTURN(u, s, peerAddr, *allocs)
		}
	}
}

func connection(ctx context.Context, room string) (connInfo, error) {
	u := fmt.Sprintf("%s/conferences/%s/connection", apiBase, url.QueryEscape(room))
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, u, http.NoBody)
	q := req.URL.Query()
	q.Add("next_gen_media_platform_allowed", "true")
	q.Add("display_name", "Гость")
	q.Add("waiting_room_supported", "true")
	req.URL.RawQuery = q.Encode()
	req.Header.Set("User-Agent", ua)
	req.Header.Set("Accept", "*/*")
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Client-Instance-Id", uuid.New().String())
	req.Header.Set("X-Telemost-Client-Version", "187.1.0")
	req.Header.Set("Idempotency-Key", uuid.New().String())
	req.Header.Set("Origin", "https://telemost.yandex.ru")
	req.Header.Set("Referer", "https://telemost.yandex.ru/")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return connInfo{}, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return connInfo{}, fmt.Errorf("HTTP %d: %.200s", resp.StatusCode, body)
	}
	var ci connInfo
	if err := json.Unmarshal(body, &ci); err != nil {
		return connInfo{}, err
	}
	if ci.ClientConfig.MediaServerURL == "" {
		return connInfo{}, fmt.Errorf("в ответе нет media_server_url")
	}
	return ci, nil
}

func serverHello(ctx context.Context, ci connInfo) ([]iceServer, string, error) {
	d := websocket.Dialer{HandshakeTimeout: 15 * time.Second}
	h := http.Header{}
	h.Set("Origin", "https://telemost.yandex.ru")
	h.Set("User-Agent", ua)
	ws, _, err := d.DialContext(ctx, ci.ClientConfig.MediaServerURL, h)
	if err != nil {
		return nil, "", err
	}
	defer ws.Close()
	meta := map[string]any{"name": "Гость", "role": "SPEAKER", "description": "", "sendAudio": false, "sendVideo": false}
	hello := map[string]any{
		"uid": uuid.New().String(),
		"hello": map[string]any{
			"participantMeta":       meta,
			"participantAttributes": map[string]any{"name": "Гость", "role": "SPEAKER", "description": ""},
			"sendAudio":             false, "sendVideo": false, "sendSharing": false,
			"participantId": ci.PeerID, "roomId": ci.RoomID, "serviceName": "telemost",
			"credentials": ci.Credentials,
			"capabilitiesOffer": map[string]any{
				"offerAnswerMode": []string{"SEPARATE"}, "initialSubscriberOffer": []string{"ON_HELLO"},
				"slotsMode": []string{"FROM_CONTROLLER"}, "simulcastMode": []string{"DISABLED", "STATIC"},
				"selfVadStatus": []string{"FROM_SERVER", "FROM_CLIENT"}, "dataChannelSharing": []string{"TO_RTP"},
			},
			"sdkInfo": map[string]any{"implementation": "browser", "version": "5.27.0", "userAgent": ua, "hwConcurrency": runtime.NumCPU()},
			"sdkInitializationId": uuid.New().String(),
			"disablePublisher": true, "disableSubscriber": false, "disableSubscriberAudio": true,
		},
	}
	if err := ws.WriteJSON(hello); err != nil {
		return nil, "", err
	}
	_ = ws.SetReadDeadline(time.Now().Add(20 * time.Second))
	for {
		var msg map[string]any
		if err := ws.ReadJSON(&msg); err != nil {
			return nil, "", err
		}
		sh, ok := msg["serverHello"].(map[string]any)
		if !ok {
			continue
		}
		keys := make([]string, 0, len(sh))
		for k := range sh {
			keys = append(keys, k)
		}
		cfg, _ := sh["rtcConfiguration"].(map[string]any)
		rawServers, _ := cfg["iceServers"].([]any)
		var out []iceServer
		for _, r := range rawServers {
			m, _ := r.(map[string]any)
			var s iceServer
			switch v := m["urls"].(type) {
			case string:
				s.URLs = []string{v}
			case []any:
				for _, x := range v {
					if str, ok := x.(string); ok {
						s.URLs = append(s.URLs, str)
					}
				}
			}
			s.Username, _ = m["username"].(string)
			s.Credential, _ = m["credential"].(string)
			if len(s.URLs) > 0 {
				out = append(out, s)
			}
		}
		return out, strings.Join(keys, ","), nil
	}
}

func probeTURN(rawURL string, s iceServer, peer *net.UDPAddr, n int) {
	if !strings.HasPrefix(rawURL, "turn:") {
		return
	}
	hostport := strings.TrimPrefix(rawURL, "turn:")
	transport := "udp"
	if i := strings.Index(hostport, "?transport="); i >= 0 {
		transport = hostport[i+len("?transport="):]
		hostport = hostport[:i]
	}
	if _, _, err := net.SplitHostPort(hostport); err != nil {
		hostport = net.JoinHostPort(hostport, "3478")
	}
	fmt.Printf("[3] TURN %s (%s)\n", hostport, transport)
	ok := 0
	for i := 0; i < n; i++ {
		start := time.Now()
		relay, closeFn, err := allocate(hostport, transport, s)
		if err != nil {
			fmt.Printf("    allocation %d: ошибка: %v\n", i+1, err)
			break
		}
		ok++
		if i == 0 {
			fmt.Printf("    allocation 1: ок за %d мс, relay %s\n", time.Since(start).Milliseconds(), relay.LocalAddr())
			// CreatePermission уходит с первым пакетом на адрес; ошибка 403 — адрес запрещён.
			_, werr := relay.WriteTo([]byte("obs-telemost-probe"), peer)
			if werr != nil {
				fmt.Printf("    пакет на наш сервер: ошибка: %v\n", werr)
			} else {
				fmt.Printf("    пакет на наш сервер: отправлен (CreatePermission принят)\n")
			}
		}
		defer closeFn()
	}
	fmt.Printf("    allocation на одних кредах: %d из %d\n", ok, n)
}

func allocate(hostport, transport string, s iceServer) (net.PacketConn, func(), error) {
	var conn net.PacketConn
	if transport == "tcp" {
		c, err := net.DialTimeout("tcp", hostport, 10*time.Second)
		if err != nil {
			return nil, nil, err
		}
		conn = turn.NewSTUNConn(c)
	} else {
		c, err := net.ListenPacket("udp4", "0.0.0.0:0")
		if err != nil {
			return nil, nil, err
		}
		conn = c
	}
	nw, _ := stdnet.NewNet()
	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr: hostport, TURNServerAddr: hostport, Conn: conn, Net: nw,
		Username: s.Username, Password: s.Credential,
		LoggerFactory: logging.NewDefaultLoggerFactory(),
	})
	if err != nil {
		conn.Close()
		return nil, nil, err
	}
	if err := tc.Listen(); err != nil {
		tc.Close()
		conn.Close()
		return nil, nil, err
	}
	type res struct {
		pc  net.PacketConn
		err error
	}
	ch := make(chan res, 1)
	go func() { pc, err := tc.Allocate(); ch <- res{pc, err} }()
	select {
	case r := <-ch:
		if r.err != nil {
			tc.Close()
			conn.Close()
			return nil, nil, r.err
		}
		return r.pc, func() { r.pc.Close(); tc.Close(); conn.Close() }, nil
	case <-time.After(15 * time.Second):
		tc.Close()
		conn.Close()
		return nil, nil, fmt.Errorf("Allocate: нет ответа 15 с")
	}
}

// expiry — срок кредов из логина вида «<unix-время>:…» (RFC TURN REST), если он там есть.
func expiry(user string) string {
	head := user
	if i := strings.IndexByte(user, ':'); i > 0 {
		head = user[:i]
	}
	var ts int64
	if _, err := fmt.Sscan(head, &ts); err != nil || ts < 1e9 {
		return "не указан в логине"
	}
	return fmt.Sprintf("%s (через %s)", time.Unix(ts, 0).Format("02.01 15:04"), time.Until(time.Unix(ts, 0)).Round(time.Minute))
}

func hostOf(u string) string {
	p, err := url.Parse(u)
	if err != nil {
		return "?"
	}
	return p.Host
}

func fail(f string, a ...any) {
	fmt.Fprintf(os.Stderr, "ОШИБКА: "+f+"\n", a...)
	os.Exit(1)
}
