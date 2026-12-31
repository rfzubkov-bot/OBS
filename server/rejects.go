package main

// 2.2.52: отказы пользователям с именем ключа и моделью телефона — для файла
// «пользователи». Видно и тех, чей телефон сам ничего не прислал.

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"
)

const (
	rejectGap     = 10 * time.Minute // повтор того же отказа пишется не чаще
	rejectLogSize = 256 << 10
)

var rejects = struct {
	sync.Mutex
	last map[string]time.Time
	more map[string]int
}{last: map[string]time.Time{}, more: map[string]int{}}

func rejectsFile() string { return filepath.Join(filepath.Dir(dbFile), "rejects.log") }

// noteReject не берёт dbMutex: его держат места вызова.
func noteReject(reason, label, deviceID string) {
	noteRejectAt(reason, label, deviceID, time.Now())
}

func noteRejectAt(reason, label, deviceID string, now time.Time) {
	if dbFile == "" {
		return
	}
	key := reason + "|" + label + "|" + deviceID
	rejects.Lock()
	defer rejects.Unlock()
	if at, ok := rejects.last[key]; ok && now.Sub(at) < rejectGap {
		rejects.more[key]++
		return
	}
	more := rejects.more[key]
	delete(rejects.more, key)
	// deviceID присылает клиент: поток разных значений не должен занять память.
	if len(rejects.last) >= 4096 {
		rejects.last, rejects.more = map[string]time.Time{}, map[string]int{}
	}
	rejects.last[key] = now
	who := "ключ не определён"
	if label != "" {
		who = "ключ «" + cleanDeviceText(label, 60) + "»"
	}
	device := getDeviceInfo(deviceID).Name
	if device == "" {
		device = "неизвестный телефон"
	}
	line := now.UTC().Format("2006-01-02 15:04 UTC") + " · " + reason + " · " + who + " · " + device
	if more > 0 {
		line += fmt.Sprintf(" · повторов до этого: %d", more)
	}
	path := rejectsFile()
	if info, err := os.Stat(path); err == nil && info.Size() > rejectLogSize {
		if data, err := os.ReadFile(path); err == nil {
			tail := data[len(data)/2:]
			os.WriteFile(path, tail[bytes.IndexByte(tail, '\n')+1:], 0o600)
		}
	}
	f, err := os.OpenFile(path, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	defer f.Close()
	f.WriteString(line + "\n")
}

func labelOf(e *PasswordEntry) string {
	if e == nil {
		return ""
	}
	return e.Label
}

func authRejectReason(e *PasswordEntry) string {
	switch {
	case e == nil:
		return "неверный пароль"
	case isPasswordExpired(e):
		return "срок закончился"
	case quotaExceeded(e):
		return "израсходован лимит трафика"
	case e.IsDeactivated:
		return "ключ отключён"
	}
	return "телефон не привязан к ключу"
}
