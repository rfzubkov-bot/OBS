package main

import (
	"fmt"
	"log"
	"sort"
	"strings"
	"sync"
	"time"
)

// Сводка отказов по паролю (2.2.1). Клиент с неверным или удалённым паролем
// переподключается каждые несколько секунд, и раньше каждая попытка давала
// строку «[WG] Отказ (неверный пароль)» / «[WRAP] Отказ: RTP AEAD auth failed».
// Теперь первая строка за минуту по каждому виду печатается сразу, остальные
// считаются и раз в минуту выводятся одной строкой со списком источников.

const authSummaryInterval = time.Minute

type authRejectKind struct {
	count   int
	sources map[string]int
}

type authRejectSummary struct {
	mu       sync.Mutex
	kinds    map[string]*authRejectKind
	shown    map[string]bool // первая строка за окно уже напечатана
	out      func(string)
	interval time.Duration
	started  bool
}

var authRejects = &authRejectSummary{out: func(s string) { log.Print(s) }, interval: authSummaryInterval}

// note — отказ вида kind (например «неверный пароль») от источника src.
// first — строка для журнала, если это первый такой отказ за окно.
func (a *authRejectSummary) note(kind, src, first string) {
	a.mu.Lock()
	if a.kinds == nil {
		a.kinds = map[string]*authRejectKind{}
		a.shown = map[string]bool{}
	}
	if !a.started {
		a.started = true
		go a.loop()
	}
	if !a.shown[kind] {
		a.shown[kind] = true
		a.mu.Unlock()
		a.out(first)
		return
	}
	k := a.kinds[kind]
	if k == nil {
		k = &authRejectKind{sources: map[string]int{}}
		a.kinds[kind] = k
	}
	k.count++
	if len(k.sources) < 64 || k.sources[src] > 0 {
		k.sources[src]++
	}
	a.mu.Unlock()
}

func (a *authRejectSummary) loop() {
	t := time.NewTicker(a.interval)
	defer t.Stop()
	for range t.C {
		a.flush()
	}
}

// flush печатает накопленное за окно и открывает новое окно.
func (a *authRejectSummary) flush() {
	a.mu.Lock()
	kinds := a.kinds
	a.kinds = map[string]*authRejectKind{}
	a.shown = map[string]bool{}
	a.mu.Unlock()
	names := make([]string, 0, len(kinds))
	for n := range kinds {
		names = append(names, n)
	}
	sort.Strings(names)
	for _, n := range names {
		if line := formatAuthRejects(n, kinds[n], a.interval); line != "" {
			a.out(line)
		}
	}
}

func formatAuthRejects(kind string, k *authRejectKind, window time.Duration) string {
	if k == nil || k.count == 0 {
		return ""
	}
	type src struct {
		name string
		n    int
	}
	list := make([]src, 0, len(k.sources))
	for name, n := range k.sources {
		list = append(list, src{name, n})
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].n != list[j].n {
			return list[i].n > list[j].n
		}
		return list[i].name < list[j].name
	})
	parts := make([]string, 0, 5)
	for i, s := range list {
		if i == 5 {
			parts = append(parts, fmt.Sprintf("ещё %d", len(list)-5))
			break
		}
		parts = append(parts, fmt.Sprintf("%s ×%d", s.name, s.n))
	}
	return fmt.Sprintf("[ОТКАЗ] %s: ещё %d за %v — %s", kind, k.count, window, strings.Join(parts, ", "))
}
