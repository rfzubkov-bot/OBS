package main

import (
	"fmt"
	"log"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Склейка одинаковых ошибок потоков (2.2.1, идея из WDTT-Plus v4). При общем
// обрыве 15–18 потоков пишут одну и ту же строку «поток не отвечает 252 с»;
// за errCoalesceWindow они сводятся в одну: «Ошибка (попытка 1) у 15 потоков:
// поток не отвечает 249–253 с — #1, #2…». Одиночная ошибка печатается как раньше.
//
// 2.2.2: адреса (IP и IP:порт) не сводятся в «диапазоны чисел» — в журнале
// 11.12 из четырёх адресов VK получалось «91–193.163–231.34–135.44–179».
// Теперь разные адреса перечисляются: «95.163.34.163, 193.203.43.2 и ещё 2».

const errCoalesceWindow = 2 * time.Second

var (
	errDigits = regexp.MustCompile(`\d+`)
	errAddr   = regexp.MustCompile(`\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?`)
)

// addrMark заменяет адрес в шаблоне сообщения, пока считаются диапазоны чисел.
const addrMark = "\x00"

type errBucket struct {
	attempt int
	first   string
	workers []int
	msgs    []string
}

type errCoalescer struct {
	mu      sync.Mutex
	buckets map[string]*errBucket
	window  time.Duration
	out     func(string)
}

var workerErrors = &errCoalescer{window: errCoalesceWindow, out: func(s string) { log.Print(s) }}

func errKey(attempt int, msg string) string {
	t := errAddr.ReplaceAllString(msg, "@")
	return strconv.Itoa(attempt) + "|" + errDigits.ReplaceAllString(t, "#")
}

func (c *errCoalescer) add(wid, attempt int, msg string) {
	key := errKey(attempt, msg)
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.buckets == nil {
		c.buckets = map[string]*errBucket{}
	}
	b, ok := c.buckets[key]
	if !ok {
		b = &errBucket{attempt: attempt, first: msg}
		c.buckets[key] = b
		time.AfterFunc(c.window, func() { c.flush(key) })
	}
	b.workers = append(b.workers, wid)
	b.msgs = append(b.msgs, msg)
}

func (c *errCoalescer) flush(key string) {
	c.mu.Lock()
	b := c.buckets[key]
	delete(c.buckets, key)
	c.mu.Unlock()
	if b != nil {
		c.out(formatErrBucket(b))
	}
}

func extractNums(s string) []int {
	var out []int
	for _, m := range errDigits.FindAllString(s, -1) {
		if n, err := strconv.Atoi(m); err == nil {
			out = append(out, n)
		}
	}
	return out
}

// mergeAddrs — адреса на одном месте в сообщениях разных потоков.
// Одинаковые — как есть; разные IP — списком (до 3, дальше «и ещё N»);
// порты показываются, только если у всех одинаковые.
func mergeAddrs(addrs []string) string {
	var ips []string
	seenIP := map[string]bool{}
	port, samePort := "", true
	for i, a := range addrs {
		ip, p := a, ""
		if j := strings.LastIndexByte(a, ':'); j >= 0 {
			ip, p = a[:j], a[j+1:]
		}
		if i == 0 {
			port = p
		} else if p != port {
			samePort = false
		}
		if !seenIP[ip] {
			seenIP[ip] = true
			ips = append(ips, ip)
		}
	}
	if len(ips) == 1 && samePort {
		return addrs[0]
	}
	shown := ips
	more := 0
	if len(ips) > 3 {
		shown, more = ips[:2], len(ips)-2
	}
	parts := make([]string, len(shown))
	for i, ip := range shown {
		parts[i] = ip
		if samePort && port != "" {
			parts[i] += ":" + port
		}
	}
	s := strings.Join(parts, ", ")
	if more > 0 {
		s += fmt.Sprintf(" и ещё %d", more)
	}
	return s
}

func formatErrBucket(b *errBucket) string {
	if len(b.workers) == 1 {
		return fmt.Sprintf("[ВОРКЕР #%d] Ошибка (попытка %d): %s", b.workers[0], b.attempt, b.first)
	}
	// Адреса — отдельно, остальные числа, которые различаются между потоками
	// (секунды), — диапазоном мин–макс.
	templ := errAddr.ReplaceAllString(b.first, addrMark)
	addrsAt := make([][]string, strings.Count(templ, addrMark))
	nums := make([][]int, len(b.msgs))
	for i, m := range b.msgs {
		as := errAddr.FindAllString(m, -1)
		for k := range addrsAt {
			if k < len(as) {
				addrsAt[k] = append(addrsAt[k], as[k])
			}
		}
		nums[i] = extractNums(errAddr.ReplaceAllString(m, addrMark))
	}
	msg := templ
	if len(nums[0]) > 0 {
		idx := 0
		msg = errDigits.ReplaceAllStringFunc(templ, func(m string) string {
			lo, hi := -1, -1
			for _, ns := range nums {
				if idx < len(ns) {
					if lo < 0 || ns[idx] < lo {
						lo = ns[idx]
					}
					if ns[idx] > hi {
						hi = ns[idx]
					}
				}
			}
			idx++
			if lo >= 0 && lo != hi {
				return fmt.Sprintf("%d–%d", lo, hi)
			}
			return m
		})
	}
	for _, as := range addrsAt {
		msg = strings.Replace(msg, addrMark, mergeAddrs(as), 1)
	}
	ws := append([]int(nil), b.workers...)
	sort.Ints(ws)
	ids := make([]string, len(ws))
	for i, w := range ws {
		ids[i] = "#" + strconv.Itoa(w)
	}
	return fmt.Sprintf("[ВОРКЕРЫ] Ошибка (попытка %d) у %d потоков: %s — %s", b.attempt, len(ws), msg, strings.Join(ids, ", "))
}

// flushAll печатает накопленное сразу — перед выходом процесса, иначе ошибки
// последних 2 с перед остановкой пропали бы из журнала.
func (c *errCoalescer) flushAll() {
	c.mu.Lock()
	keys := make([]string, 0, len(c.buckets))
	for k := range c.buckets {
		keys = append(keys, k)
	}
	c.mu.Unlock()
	for _, k := range keys {
		c.flush(k)
	}
}
