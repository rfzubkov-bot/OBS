package main

import (
	"encoding/base64"
	"testing"
)

func TestAWGPeerIPAndSettings(t *testing.T) {
	if awgPeerIP(0).String() != "10.77.0.2" || awgPeerIP(254).String() != "10.77.1.0" {
		t.Fatal(awgPeerIP(0), awgPeerIP(254))
	}
	dir := t.TempDir()
	a, err := loadAWGSettings(dir)
	if err != nil {
		t.Fatal(err)
	}
	b, err := loadAWGSettings(dir)
	if err != nil || a != b {
		t.Fatal("настройки должны сохраняться", err)
	}
	for _, s := range []int{a.S1, a.S2, a.S3, a.S4} {
		if s < 12 || s > 39 {
			t.Fatalf("S вне диапазона: %d", s)
		}
	}
}

// Без ключа в приветствии (старый клиент) и без AmneziaWG ответ не меняется.
func TestAWGOfferOnlyOnRequest(t *testing.T) {
	var off *awgServer
	field := "awg=" + base64.RawURLEncoding.EncodeToString(make([]byte, 32))
	if off.offer("d", []string{"d", "p", field}) != "" {
		t.Fatal("выключенный сервер не должен предлагать")
	}
	if (&awgServer{}).offer("d", []string{"d", "p", "gen=1"}) != "" {
		t.Fatal("старому клиенту поле не добавляется")
	}
}

// Две установки на одной машине не делят интерфейс, подсеть и порт (журнал 25.12).
func TestAWGSecondInstanceIsSeparate(t *testing.T) {
	if awgIfaceName != "wdttawg" || awgPortFor(awgDefaultPort) != 56010 {
		t.Fatal(awgIfaceName, awgPortFor(awgDefaultPort))
	}
	applyInstance("obs")
	if awgIfaceName != "obsawg" || awgPeerIP(0).String() != "10.78.0.2" ||
		awgPortFor(awgDefaultPort) != 57010 || awgPortFor(0) != 0 || awgPortFor(5000) != 5000 {
		t.Fatal(awgIfaceName, awgPeerIP(0), awgPortFor(awgDefaultPort))
	}
}
