package main

import (
	"bufio"
	"bytes"
	"crypto/subtle"
	"io"
	"net"
	"net/textproto"
	"strings"
	"time"
)

// apiProxyKey — ключ входа в прокси API (-api-key). Пусто — проверки нет (старое приложение).
var apiProxyKey string

const apiKeyHeader = "X-Obs-Key"

// checkAPIKey читает заголовки первого HTTP-запроса и пускает дальше, только если в них
// верный ключ. Возвращает прочитанные байты (без заголовка ключа) для отправки серверу.
func checkAPIKey(c net.Conn, key string) (io.Reader, bool) {
	if key == "" {
		return bytes.NewReader(nil), true
	}
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	defer c.SetReadDeadline(time.Time{})
	br := bufio.NewReaderSize(c, 8192)
	var head bytes.Buffer
	found := false
	for i := 0; i < 100; i++ {
		line, err := br.ReadString('\n')
		if err != nil {
			return nil, false
		}
		if name, value, ok := strings.Cut(line, ":"); ok && i > 0 &&
			textproto.CanonicalMIMEHeaderKey(strings.TrimSpace(name)) == apiKeyHeader {
			if subtle.ConstantTimeCompare([]byte(strings.TrimSpace(value)), []byte(key)) == 1 {
				found = true
			}
			continue // ключ серверу не нужен
		}
		head.WriteString(line)
		if line == "\r\n" || line == "\n" {
			break
		}
	}
	if !found {
		return nil, false
	}
	// Тело запроса и следующие байты уже могли попасть в буфер.
	rest, _ := br.Peek(br.Buffered())
	head.Write(rest)
	return &head, true
}
