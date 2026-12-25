package main

// AmneziaWG — вторая оболочка прямого пути raw-клиентов (2.2.28, план п. 18).
// Отдельный интерфейс wdttawg и UDP-порт. Внутри клиент шлёт те же пакеты
// raw-протокола на 10.77.0.1:<raw-порт>, поэтому роутер и проверка пароля не
// меняются. Из туннеля доступен только raw-порт, дальше него пакеты не идут.
// Пиры живут в памяти: клиент присылает свой ключ в каждом GETCONF_RAW.

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
)

const (
	awgMaxPeers       = 60000
	awgDefaultPort    = 56010
	awgObsPort        = 57010
	awgSharedIfaceOld = "wdttawg" // до 2.2.44 общий для обеих установок
)

// Вторая установка на той же машине меняет имя и подсеть в applyInstance.
var (
	awgIfaceName = awgSharedIfaceOld
	awgServerIP  = "10.77.0.1"
)

// awgPortFor: порт 0 — выключен, порт по умолчанию у второй установки свой.
func awgPortFor(port int) int {
	if port == awgDefaultPort && awgIfaceName != awgSharedIfaceOld {
		return awgObsPort
	}
	return port
}

type awgSettings struct {
	PrivateKey string `json:"private_key"` // hex
	HeaderKey  string `json:"header_key"`  // hex
	S1         int    `json:"s1"`
	S2         int    `json:"s2"`
	S3         int    `json:"s3"`
	S4         int    `json:"s4"`
}

type awgPeer struct {
	ip  netip.Addr
	pub string // hex
}

type awgServer struct {
	mu        sync.Mutex
	dev       *device.Device
	set       awgSettings
	publicKey string
	port      int
	rawPort   int
	peers     map[string]*awgPeer // по deviceID
}

// awgSrv — nil, если AmneziaWG выключен или не поднялся.
var awgSrv *awgServer

// loadAWGSettings читает awg.json или создаёт его со случайными значениями.
func loadAWGSettings(dir string) (awgSettings, error) {
	var s awgSettings
	path := filepath.Join(dir, "awg.json")
	if b, err := os.ReadFile(path); err == nil {
		if err := json.Unmarshal(b, &s); err != nil {
			return s, fmt.Errorf("%s: %w", path, err)
		}
		return s, nil
	}
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return s, err
	}
	rnd := make([]byte, 40)
	if _, err := rand.Read(rnd); err != nil {
		return s, err
	}
	// Защите заголовка нужно не меньше 12 байт в каждом S.
	pad := func(i int) int { return 12 + int(binary.BigEndian.Uint16(rnd[32+2*i:]))%28 }
	s = awgSettings{
		PrivateKey: hex.EncodeToString(key.Bytes()),
		HeaderKey:  hex.EncodeToString(rnd[:32]),
		S1:         pad(0), S2: pad(1), S3: pad(2), S4: 12 + pad(3)%12,
	}
	b, err := json.Marshal(s)
	if err != nil {
		return s, err
	}
	return s, os.WriteFile(path, b, 0o600)
}

// awgFirewall: снаружи открыт UDP-порт AmneziaWG; из туннеля — только raw-порт.
func awgFirewall(port, rawPort int) error {
	if !commandExists("iptables") {
		return fmt.Errorf("нет iptables — без него из туннеля был бы открыт весь сервер")
	}
	if awgIfaceName != awgSharedIfaceOld {
		// Правила этой установки до 2.2.44 закрыли бы интерфейс соседней.
		for _, r := range [][]string{
			{"INPUT", "-i", awgSharedIfaceOld, "-j", "DROP"},
			{"INPUT", "-i", awgSharedIfaceOld, "-p", "udp", "--dport", strconv.Itoa(rawPort), "-j", "ACCEPT"},
			{"FORWARD", "-i", awgSharedIfaceOld, "-j", "DROP"},
			{"INPUT", "-p", "udp", "--dport", strconv.Itoa(awgDefaultPort), "-j", "ACCEPT"},
		} {
			runCmdSilent("iptables", append(append([]string{"-D"}, r...), "-m", "comment", "--comment", iptRawComment)...)
		}
	}
	rules := [][]string{
		// Порядок вставки в начало цепочки: сначала запрет, поверх него разрешение.
		{"INPUT", "-i", awgIfaceName, "-j", "DROP"},
		{"INPUT", "-i", awgIfaceName, "-p", "udp", "--dport", strconv.Itoa(rawPort), "-j", "ACCEPT"},
		{"FORWARD", "-i", awgIfaceName, "-j", "DROP"},
		{"INPUT", "-p", "udp", "--dport", strconv.Itoa(port), "-j", "ACCEPT"},
	}
	for _, r := range rules {
		spec := append(append([]string{}, r[1:]...), "-m", "comment", "--comment", iptRawComment)
		runCmdSilent("iptables", append([]string{"-D", r[0]}, spec...)...)
		if out, err := runCmd("iptables", append([]string{"-I", r[0], "1"}, spec...)...); err != nil {
			return fmt.Errorf("iptables %s: %s", strings.Join(r, " "), out)
		}
	}
	return nil
}

// startAWG поднимает интерфейс; при ошибке сервер работает без AmneziaWG.
func startAWG(configDir string, port, rawPort int) (*awgServer, error) {
	set, err := loadAWGSettings(configDir)
	if err != nil {
		return nil, err
	}
	privBytes, err := hex.DecodeString(set.PrivateKey)
	if err != nil {
		return nil, err
	}
	priv, err := ecdh.X25519().NewPrivateKey(privBytes)
	if err != nil {
		return nil, err
	}
	// Правила ставятся до интерфейса: ни мгновения открытого туннеля.
	if err := awgFirewall(port, rawPort); err != nil {
		return nil, err
	}
	runCmdSilent("ip", "link", "del", awgIfaceName)
	time.Sleep(100 * time.Millisecond)
	tunDev, err := tun.CreateTUN(awgIfaceName, 1420)
	if err != nil {
		return nil, fmt.Errorf("TUN: %w", err)
	}
	dev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[AWG] "))
	err = dev.IpcSet(fmt.Sprintf("private_key=%s\nlisten_port=%d\njc=4\njmin=40\njmax=70\ns1=%d\ns2=%d\ns3=%d\ns4=%d\n"+
		"h1=1\nh2=2\nh3=3\nh4=4\nheader_protection_key=%s\n",
		set.PrivateKey, port, set.S1, set.S2, set.S3, set.S4, set.HeaderKey))
	if err == nil {
		err = dev.Up()
	}
	for _, cmd := range [][]string{
		{"addr", "add", awgServerIP + "/16", "dev", awgIfaceName},
		{"link", "set", "up", "dev", awgIfaceName},
	} {
		if err != nil {
			break
		}
		if out, e := runCmd("ip", cmd...); e != nil && !strings.Contains(out, "File exists") {
			err = fmt.Errorf("ip %s: %s", strings.Join(cmd, " "), out)
		}
	}
	if err != nil {
		dev.Close()
		return nil, err
	}
	return &awgServer{
		dev: dev, set: set, port: port, rawPort: rawPort,
		publicKey: hex.EncodeToString(priv.PublicKey().Bytes()),
		peers:     map[string]*awgPeer{},
	}, nil
}

// awgPeerIP — n-й адрес клиента в /16 сервера, начиная с x.x.0.2.
func awgPeerIP(n int) netip.Addr {
	v := n + 2
	a := netip.MustParseAddr(awgServerIP).As4()
	return netip.AddrFrom4([4]byte{a[0], a[1], byte(v >> 8), byte(v)})
}

// offer регистрирует ключ из приветствия и возвращает поле для RAWCONF;
// пустая строка — клиент не просил или AmneziaWG выключен.
// Вызывать только после проверки пароля.
func (a *awgServer) offer(deviceID string, parts []string) string {
	if a == nil {
		return ""
	}
	var pub []byte
	for _, p := range parts {
		if v, ok := strings.CutPrefix(p, "awg="); ok {
			pub, _ = base64.RawURLEncoding.DecodeString(v)
		}
	}
	if len(pub) != 32 {
		return ""
	}
	pubHex := hex.EncodeToString(pub)

	a.mu.Lock()
	defer a.mu.Unlock()
	peer := a.peers[deviceID]
	if peer == nil {
		if len(a.peers) >= awgMaxPeers {
			return ""
		}
		peer = &awgPeer{ip: awgPeerIP(len(a.peers))}
	}
	if peer.pub != pubHex {
		cfg := ""
		if peer.pub != "" {
			cfg = fmt.Sprintf("public_key=%s\nremove=true\n", peer.pub)
		}
		cfg += fmt.Sprintf("public_key=%s\nreplace_allowed_ips=true\nallowed_ip=%s/32\n", pubHex, peer.ip)
		if err := a.dev.IpcSet(cfg); err != nil {
			log.Printf("[AWG] ключ устройства %s не принят: %v", deviceID, err)
			return ""
		}
		peer.pub = pubHex
		a.peers[deviceID] = peer
	}
	return fmt.Sprintf("|awg=%s,%d,%s,%s,%s,%d,%d,%d,%d,%d",
		a.publicKey, a.port, peer.ip, awgServerIP, a.set.HeaderKey,
		a.set.S1, a.set.S2, a.set.S3, a.set.S4, a.rawPort)
}
