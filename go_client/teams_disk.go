package main

// Креды гостя VK Teams на диске (2.1.5).
//
// Раньше кэш жил только в памяти процесса: каждый перезапуск клиента (смена
// мощности, сети, экономия потоков) регистрировал нового гостя VK. Теперь
// креды переживают перезапуск и используются, пока не устарели
// (teamsReuseMaxAge) или пока их не выбросил массовый обрыв (teamsDropStale).
//
// Защита от нерабочих кредов: запись помечается «на проверке», когда туннель
// берёт её в работу, и пометка снимается на первом поднятом потоке (READY).
// Если при старте запись так и осталась на проверке — с ней не поднялся ни
// один поток: она выбрасывается, и регистрируется новый гость.
//
// Файл лежит в рабочей папке клиента (приватная папка приложения), права 0600.

import (
	"encoding/json"
	"log"
	"os"
	"strconv"
	"sync/atomic"
	"time"
)

var teamsDiskPath = "teams-creds.json"

type teamsDiskEntry struct {
	Username    string    `json:"u"`
	Password    string    `json:"p"`
	ServerAddrs []string  `json:"s"`
	ExpiresAt   time.Time `json:"e"`
	Link        string    `json:"l"`
	MintedAt    time.Time `json:"m"`
	Pending     bool      `json:"pending"`
}

var (
	teamsDiskLoaded  bool             // под teamsCredMu
	teamsCredPending = map[int]bool{} // под teamsCredMu
	teamsAnyPending  atomic.Bool
)

// teamsDiskLoadLocked читает файл один раз за запуск. Вызывать под teamsCredMu.
func teamsDiskLoadLocked(now time.Time) {
	if teamsDiskLoaded {
		return
	}
	teamsDiskLoaded = true
	data, err := os.ReadFile(teamsDiskPath)
	if err != nil {
		return
	}
	var stored map[string]teamsDiskEntry
	if json.Unmarshal(data, &stored) != nil {
		return
	}
	loaded, dropped := 0, 0
	for k, e := range stored {
		key, err := strconv.Atoi(k)
		if err != nil {
			continue
		}
		if e.Pending {
			dropped++
			continue
		}
		if !now.Before(e.ExpiresAt) || now.Sub(e.MintedAt) > teamsReuseMaxAge {
			continue
		}
		if _, ok := teamsCredCache[key]; ok {
			continue
		}
		teamsCredCache[key] = teamsCachedCred{
			creds: TurnCredentials{
				Username:    e.Username,
				Password:    e.Password,
				ServerAddrs: append([]string(nil), e.ServerAddrs...),
				ExpiresAt:   e.ExpiresAt,
				Link:        e.Link,
			},
			mintedAt: e.MintedAt,
		}
		loaded++
	}
	if dropped > 0 {
		log.Printf("[VK Teams] Креды прошлого запуска не подняли ни одного потока (%d) — беру нового гостя", dropped)
	}
	if loaded > 0 {
		log.Printf("[VK Teams] Креды прошлого запуска ещё живы (%d) — новый гость не нужен", loaded)
	}
	if dropped > 0 {
		teamsDiskSaveLocked()
	}
}

// teamsDiskSaveLocked пишет кэш на диск. Вызывать под teamsCredMu.
func teamsDiskSaveLocked() {
	stored := make(map[string]teamsDiskEntry, len(teamsCredCache))
	for k, c := range teamsCredCache {
		stored[strconv.Itoa(k)] = teamsDiskEntry{
			Username:    c.creds.Username,
			Password:    c.creds.Password,
			ServerAddrs: c.creds.ServerAddrs,
			ExpiresAt:   c.creds.ExpiresAt,
			Link:        c.creds.Link,
			MintedAt:    c.mintedAt,
			Pending:     teamsCredPending[k],
		}
	}
	data, err := json.Marshal(stored)
	if err != nil {
		return
	}
	tmp := teamsDiskPath + ".tmp"
	if os.WriteFile(tmp, data, 0600) != nil {
		return
	}
	if os.Rename(tmp, teamsDiskPath) != nil {
		_ = os.Remove(tmp)
		return
	}
	_ = os.Chmod(teamsDiskPath, 0600)
}

// teamsMarkInUse — туннель взял креды звонка в работу: «на проверке».
func teamsMarkInUse(cacheID string) {
	teamsCredMu.Lock()
	defer teamsCredMu.Unlock()
	key := hashCacheKey(cacheID)
	if _, ok := teamsCredCache[key]; !ok {
		return
	}
	teamsCredPending[key] = true
	teamsAnyPending.Store(true)
	teamsDiskSaveLocked()
}

// teamsMarkReady — поднялся поток (READY): креды рабочие, пометки снимаются.
func teamsMarkReady() {
	if !teamsAnyPending.Load() {
		return
	}
	teamsCredMu.Lock()
	defer teamsCredMu.Unlock()
	if len(teamsCredPending) == 0 {
		teamsAnyPending.Store(false)
		return
	}
	teamsCredPending = map[int]bool{}
	teamsAnyPending.Store(false)
	teamsDiskSaveLocked()
}

// teamsForgetLocked убирает запись из кэша и с диска. Вызывать под teamsCredMu.
func teamsForgetLocked(key int) {
	delete(teamsCredCache, key)
	delete(teamsCredPending, key)
	teamsDiskSaveLocked()
}
