// SPDX-License-Identifier: MIT
// proxy_link.go — vless, vmess, trojan, ss, socks, http(s), hysteria2 links → an Xray outbound.

package main

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
)

// proxyServer is what the client shows and pings: the server of the link.
type proxyServer struct {
	Protocol string
	Host     string
	Port     int
	Name     string
}

// parseProxyLink turns a share link into an Xray outbound (tag "proxy").
func parseProxyLink(link string) (map[string]any, proxyServer, error) {
	link = strings.TrimSpace(link)
	scheme := strings.ToLower(strings.SplitN(link, "://", 2)[0])
	switch scheme {
	case "vless":
		return parseVless(link)
	case "vmess":
		return parseVmess(link)
	case "trojan":
		return parseTrojan(link)
	case "ss":
		return parseShadowsocks(link)
	case "socks", "socks5":
		return parsePlainProxy(link, "socks")
	case "http", "https":
		return parsePlainProxy(link, "http")
	case "hysteria2", "hy2":
		return parseHysteria2(link)
	}
	return nil, proxyServer{}, fmt.Errorf("неизвестный тип ключа %q (нужен vless, vmess, trojan, ss, socks, http или hysteria2)", scheme)
}

// parsePlainProxy — socks:// и http(s):// прокси. Логин и пароль — открыто или base64 (v2rayN).
func parsePlainProxy(link, protocol string) (map[string]any, proxyServer, error) {
	u, err := url.Parse(link)
	if err != nil {
		return nil, proxyServer{}, fmt.Errorf("ссылка: %w", err)
	}
	host, port, err := splitHostPort(u.Host)
	if err != nil {
		return nil, proxyServer{}, err
	}
	server := map[string]any{}
	if u.User != nil {
		user := u.User.Username()
		pass, ok := u.User.Password()
		if !ok {
			if raw, err := decodeB64Loose(user); err == nil {
				if a, b, found := strings.Cut(string(raw), ":"); found {
					user, pass = a, b
				}
			}
		}
		server["user"], server["pass"] = user, pass
	}
	out := map[string]any{
		"tag":      "proxy",
		"protocol": protocol,
		"settings": flat(host, port, server),
	}
	if strings.HasPrefix(strings.ToLower(link), "https://") {
		out["streamSettings"] = streamSettings(u.Query(), "tcp", "tls", host)
	}
	return out, proxyServer{protocol, host, port, linkName(u)}, nil
}

func parseHysteria2(link string) (map[string]any, proxyServer, error) {
	u, err := url.Parse(link)
	if err != nil {
		return nil, proxyServer{}, fmt.Errorf("ссылка: %w", err)
	}
	if u.User == nil {
		return nil, proxyServer{}, fmt.Errorf("в ссылке hysteria2 нет пароля")
	}
	hostport := u.Host
	if u.Port() == "" {
		hostport = net.JoinHostPort(u.Hostname(), "443")
	}
	host, port, err := splitHostPort(hostport)
	if err != nil {
		return nil, proxyServer{}, err
	}
	auth := u.User.Username()
	if pass, ok := u.User.Password(); ok {
		auth += ":" + pass
	}
	q := u.Query()
	if q.Get("obfs") != "" {
		return nil, proxyServer{}, fmt.Errorf("hysteria2 с obfs пока не поддерживается")
	}
	tls := map[string]any{"serverName": orDefault(q.Get("sni"), host), "alpn": []any{"h3"}}
	if pin := q.Get("pinSHA256"); pin != "" {
		tls["pinnedPeerCertSha256"] = strings.ReplaceAll(pin, ":", "")
	}
	out := map[string]any{
		"tag":      "proxy",
		"protocol": "hysteria",
		"settings": map[string]any{"version": 2, "address": host, "port": port},
		"streamSettings": map[string]any{
			"network":          "hysteria",
			"security":         "tls",
			"tlsSettings":      tls,
			"hysteriaSettings": map[string]any{"version": 2, "auth": auth},
		},
	}
	return out, proxyServer{"hysteria2", host, port, linkName(u)}, nil
}

// flat — настройки исходящего в формате нового Xray: адрес и учётные данные на одном уровне.
func flat(host string, port int, account map[string]any) map[string]any {
	account["address"], account["port"] = host, port
	return account
}

func linkName(u *url.URL) string {
	if u.Fragment == "" {
		return ""
	}
	if s, err := url.PathUnescape(u.Fragment); err == nil {
		return s
	}
	return u.Fragment
}

func splitHostPort(hostport string) (string, int, error) {
	host, portStr, err := net.SplitHostPort(hostport)
	if err != nil {
		return "", 0, fmt.Errorf("адрес сервера %q: %w", hostport, err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return "", 0, fmt.Errorf("порт сервера %q", portStr)
	}
	return host, port, nil
}

// streamSettings from the common query parameters (v2rayN / Xray share format).
func streamSettings(q url.Values, network, security, defaultSNI string) map[string]any {
	if network == "" {
		network = "tcp"
	}
	switch network {
	case "h2", "http":
		network = "xhttp"
	case "splithttp":
		network = "xhttp"
	}
	ss := map[string]any{"network": network}
	host := q.Get("host")
	path := q.Get("path")
	switch network {
	case "ws":
		ws := map[string]any{"path": orDefault(path, "/")}
		if host != "" {
			ws["host"] = host
		}
		ss["wsSettings"] = ws
	case "grpc":
		ss["grpcSettings"] = map[string]any{
			"serviceName": orDefault(q.Get("serviceName"), path),
			"multiMode":   q.Get("mode") == "multi",
		}
	case "httpupgrade":
		hu := map[string]any{"path": orDefault(path, "/")}
		if host != "" {
			hu["host"] = host
		}
		ss["httpupgradeSettings"] = hu
	case "xhttp":
		xh := map[string]any{"path": orDefault(path, "/")}
		if host != "" {
			xh["host"] = host
		}
		if m := q.Get("mode"); m != "" {
			xh["mode"] = m
		}
		if extra := q.Get("extra"); extra != "" {
			var e any
			if json.Unmarshal([]byte(extra), &e) == nil {
				xh["extra"] = e
			}
		}
		ss["xhttpSettings"] = xh
	case "tcp":
		if q.Get("headerType") == "http" {
			req := map[string]any{"path": []string{orDefault(path, "/")}}
			if host != "" {
				req["headers"] = map[string]any{"Host": strings.Split(host, ",")}
			}
			ss["tcpSettings"] = map[string]any{"header": map[string]any{"type": "http", "request": req}}
		}
	case "kcp":
		kcp := map[string]any{}
		if h := q.Get("headerType"); h != "" {
			kcp["header"] = map[string]any{"type": h}
		}
		if seed := q.Get("seed"); seed != "" {
			kcp["seed"] = seed
		}
		ss["kcpSettings"] = kcp
	}

	sni := orDefault(q.Get("sni"), orDefault(q.Get("peer"), orDefault(host, defaultSNI)))
	fp := q.Get("fp")
	switch security {
	case "tls":
		tls := map[string]any{"serverName": sni}
		if fp != "" {
			tls["fingerprint"] = fp
		}
		if alpn := q.Get("alpn"); alpn != "" {
			tls["alpn"] = strings.Split(alpn, ",")
		}
		ss["security"] = "tls"
		ss["tlsSettings"] = tls
	case "reality":
		r := map[string]any{
			"serverName":  sni,
			"fingerprint": orDefault(fp, "chrome"),
			"publicKey":   q.Get("pbk"),
			"shortId":     q.Get("sid"),
		}
		if spx := q.Get("spx"); spx != "" {
			r["spiderX"] = spx
		}
		if pqv := q.Get("pqv"); pqv != "" {
			r["mldsa65Verify"] = pqv
		}
		ss["security"] = "reality"
		ss["realitySettings"] = r
	default:
		ss["security"] = "none"
	}
	return ss
}

func orDefault(v, def string) string {
	if strings.TrimSpace(v) == "" {
		return def
	}
	return v
}

func parseVless(link string) (map[string]any, proxyServer, error) {
	u, err := url.Parse(link)
	if err != nil {
		return nil, proxyServer{}, fmt.Errorf("ссылка vless: %w", err)
	}
	host, port, err := splitHostPort(u.Host)
	if err != nil {
		return nil, proxyServer{}, err
	}
	id := u.User.Username()
	if id == "" {
		return nil, proxyServer{}, fmt.Errorf("в ссылке vless нет UUID")
	}
	q := u.Query()
	user := map[string]any{"id": id, "encryption": orDefault(q.Get("encryption"), "none")}
	if flow := q.Get("flow"); flow != "" {
		user["flow"] = flow
	}
	out := map[string]any{
		"tag":      "proxy",
		"protocol": "vless",
		"settings": flat(host, port, user),
		"streamSettings": streamSettings(q, q.Get("type"), strings.ToLower(q.Get("security")), host),
	}
	return out, proxyServer{"vless", host, port, linkName(u)}, nil
}

func parseTrojan(link string) (map[string]any, proxyServer, error) {
	u, err := url.Parse(link)
	if err != nil {
		return nil, proxyServer{}, fmt.Errorf("ссылка trojan: %w", err)
	}
	host, port, err := splitHostPort(u.Host)
	if err != nil {
		return nil, proxyServer{}, err
	}
	pass := u.User.Username()
	if pass == "" {
		return nil, proxyServer{}, fmt.Errorf("в ссылке trojan нет пароля")
	}
	q := u.Query()
	security := strings.ToLower(orDefault(q.Get("security"), "tls"))
	out := map[string]any{
		"tag":            "proxy",
		"protocol":       "trojan",
		"settings":       flat(host, port, map[string]any{"password": pass}),
		"streamSettings": streamSettings(q, q.Get("type"), security, host),
	}
	return out, proxyServer{"trojan", host, port, linkName(u)}, nil
}

func decodeB64Loose(s string) ([]byte, error) {
	s = strings.TrimSpace(s)
	s = strings.NewReplacer("-", "+", "_", "/").Replace(s)
	if m := len(s) % 4; m != 0 {
		s += strings.Repeat("=", 4-m)
	}
	return base64.StdEncoding.DecodeString(s)
}

func parseVmess(link string) (map[string]any, proxyServer, error) {
	raw, err := decodeB64Loose(strings.TrimPrefix(strings.TrimSpace(link), "vmess://"))
	if err != nil {
		return nil, proxyServer{}, fmt.Errorf("ссылка vmess: не Base64")
	}
	var v map[string]any
	if err := json.Unmarshal(raw, &v); err != nil {
		return nil, proxyServer{}, fmt.Errorf("ссылка vmess: %w", err)
	}
	str := func(k string) string {
		switch x := v[k].(type) {
		case string:
			return x
		case float64:
			return strconv.Itoa(int(x))
		}
		return ""
	}
	host := str("add")
	port, _ := strconv.Atoi(str("port"))
	if host == "" || port <= 0 || str("id") == "" {
		return nil, proxyServer{}, fmt.Errorf("ссылка vmess: нет адреса, порта или id")
	}
	q := url.Values{}
	q.Set("host", str("host"))
	q.Set("path", str("path"))
	q.Set("sni", str("sni"))
	q.Set("fp", str("fp"))
	q.Set("alpn", str("alpn"))
	q.Set("headerType", str("type"))
	q.Set("serviceName", str("path"))
	if str("net") == "grpc" && str("type") == "multi" {
		q.Set("mode", "multi")
	}
	security := strings.ToLower(str("tls"))
	if security != "tls" && security != "reality" {
		security = "none"
	}
	out := map[string]any{
		"tag":      "proxy",
		"protocol": "vmess",
		"settings": flat(host, port, map[string]any{"id": str("id"), "security": orDefault(str("scy"), "auto")}),
		"streamSettings": streamSettings(q, str("net"), security, host),
	}
	return out, proxyServer{"vmess", host, port, str("ps")}, nil
}

func parseShadowsocks(link string) (map[string]any, proxyServer, error) {
	rest := strings.TrimPrefix(strings.TrimSpace(link), "ss://")
	name := ""
	if i := strings.Index(rest, "#"); i >= 0 {
		name, _ = url.PathUnescape(rest[i+1:])
		rest = rest[:i]
	}
	if i := strings.Index(rest, "?"); i >= 0 {
		rest = rest[:i] // plugins are not supported
	}
	var method, pass, hostport string
	if at := strings.LastIndex(rest, "@"); at >= 0 {
		// SIP002: base64(method:password)@host:port, or plain method:password@host:port
		cred := rest[:at]
		hostport = rest[at+1:]
		if dec, err := decodeB64Loose(cred); err == nil && strings.Contains(string(dec), ":") {
			cred = string(dec)
		} else if un, err := url.PathUnescape(cred); err == nil {
			cred = un
		}
		method, pass, _ = strings.Cut(cred, ":")
	} else {
		dec, err := decodeB64Loose(rest)
		if err != nil {
			return nil, proxyServer{}, fmt.Errorf("ссылка ss: не Base64")
		}
		cred, hp, ok := strings.Cut(string(dec), "@")
		if !ok {
			return nil, proxyServer{}, fmt.Errorf("ссылка ss: нет адреса сервера")
		}
		hostport = hp
		method, pass, _ = strings.Cut(cred, ":")
	}
	hostport = strings.TrimSuffix(hostport, "/")
	host, port, err := splitHostPort(hostport)
	if err != nil {
		return nil, proxyServer{}, err
	}
	if method == "" || pass == "" {
		return nil, proxyServer{}, fmt.Errorf("ссылка ss: нет метода или пароля")
	}
	out := map[string]any{
		"tag":      "proxy",
		"protocol": "shadowsocks",
		"settings": flat(host, port, map[string]any{"method": method, "password": pass}),
	}
	return out, proxyServer{"shadowsocks", host, port, name}, nil
}

// xrayConfigJSON: a local SOCKS5 inbound for tun2socks and the key as the only way out.
// bridgeSocks (host:port, may be empty): the key's own connection to its server goes
// through this SOCKS5 — the WDTT tunnel — instead of the phone's network.
func xrayConfigJSON(outbound map[string]any, socksPort int, bridgeSocks ...string) ([]byte, error) {
	outbounds := []any{outbound, map[string]any{"tag": "direct", "protocol": "freedom"}}
	if len(bridgeSocks) > 0 && bridgeSocks[0] != "" {
		host, portStr, err := net.SplitHostPort(bridgeSocks[0])
		if err != nil {
			return nil, err
		}
		port, _ := strconv.Atoi(portStr)
		ss, _ := outbound["streamSettings"].(map[string]any)
		if ss == nil {
			ss = map[string]any{}
			outbound["streamSettings"] = ss
		}
		ss["sockopt"] = map[string]any{"dialerProxy": "wdtt"}
		outbounds = append(outbounds, map[string]any{
			"tag": "wdtt", "protocol": "socks",
			"settings": flat(host, port, map[string]any{"user": localSocksAuth.user, "pass": localSocksAuth.pass}),
		})
	}
	return xrayConfigJSONWith(outbounds, socksPort)
}

func xrayConfigJSONWith(outbounds []any, socksPort int) ([]byte, error) {
	cfg := map[string]any{
		"log": map[string]any{"loglevel": "warning", "access": "none"},
		"inbounds": []any{map[string]any{
			"tag":      "socks-in",
			"listen":   "127.0.0.1",
			"port":     socksPort,
			"protocol": "socks",
			// 2.2.63: без пароля любое приложение телефона выходило бы через ключ (local_auth.go).
			"settings": map[string]any{"auth": "password", "udp": true, "ip": "127.0.0.1",
				"accounts": []any{map[string]any{"user": localSocksAuth.user, "pass": localSocksAuth.pass}}},
			"sniffing": map[string]any{"enabled": true, "destOverride": []string{"http", "tls", "quic"}, "routeOnly": true},
		}},
		"outbounds": outbounds,
	}
	return json.Marshal(cfg)
}
