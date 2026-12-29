package main

import (
	"crypto/rand"
	"encoding/hex"
)

// 2.2.63: локальные SOCKS5 (Xray для ключей и мост к туннелю WDTT) слушают 127.0.0.1, а туда
// может подключиться любое приложение телефона, выйти через сервер ключа и узнать его IP
// (так VPN вычисляют российские приложения). Поэтому вход — по случайному логину и паролю,
// новому при каждом запуске клиента; знает их только сам клиент.
type localAuth struct{ user, pass string }

var localSocksAuth = newLocalAuth()

func newLocalAuth() localAuth {
	return localAuth{user: randomHex(8), pass: randomHex(16)}
}

func randomHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic("crypto/rand: " + err.Error())
	}
	return hex.EncodeToString(b)
}
